# Merchant Settlement Tracker

A small merchant sells something for 45.00. The processor charges the card, keeps a fee, puts the rest into a payout with
the day's other charges and refunds, and one to three business days later a single amount shows up at the bank with a
shortened reference. Merchant Settlement Tracker checks that whole chain from four CSV exports and lists what does not
add up: missing, duplicate, partial and inconsistent payments, each with the reason and the amounts on both sides.

It is meant for one business and its bookkeeper. It runs on your own machine and talks to nothing but its database.

![The review queue lists each problem with its reason, expected and actual amounts](docs/review.png)

## Quick start

You need Docker with Compose.

```sh
git clone https://github.com/mislam09/merchant-settlement-tracker.git
cd merchant-settlement-tracker
TRACKER_PASSWORD='choose a password' docker compose up -d --build
```

Open http://127.0.0.1:18100 and sign in as `owner`. If you set no password, a random one is written to
`docker compose logs app` at each start.

To try it with the [synthetic sample files](samples/README.md):

1. In **Settings**, enter `EXAMPLEPAY` as the word that marks bank lines from the processor, and save.
2. In **Imports**, choose all files from `samples/2026-11` and `samples/2026-12`, except `synthetic-sales-resent.csv`.
   Import that one afterwards.
3. **Review** then holds 21 items that cover every kind of problem the tracker knows.

`docker compose down` stops it and keeps the data. Add `-v` to delete the data too.

## What it does

**Import.** Four kinds of file are recognised by these column names and common variants. Other layouts, delimiters, date
patterns and decimal commas can be described under Settings, File formats.

| File | Needed columns | Used if present |
| --- | --- | --- |
| Sales | `order_id`, `sold_at`, `amount` | `currency`, `tender`, `payment_id` |
| Processor entries | `entry_id`, `type`, `created_at`, `gross` | `fee`, `net`, `currency`, `order_id`, `charge_id`, `payout_id` |
| Payouts | `payout_id`, `initiated_on`, `amount` | `currency`, `bank_reference` |
| Bank statement | `booked_on`, and `amount` or `credit` with `debit` | `currency`, `description`, `reference`, `line_id` |

Without `payout_id`, payouts are compared with the bank but not with the entries they are made of. On dates that no payout
report covers either, each day's entries are expected at the bank as one deposit. Columns that are not
recognised are named on the page of the import. Many bank exports have no `currency` column. Set the currency of such files
in **Settings** first. A `fee` is positive if you pay it. If every charge in a file has a negative fee, those are read as
costs too.

Importing a file twice, or a file that overlaps an earlier one, adds nothing twice. Two identical bank lines in one file
stay two lines. If a known id comes back with other contents, the recorded version stays and the difference goes to
review. Bad rows are listed with their line number and reason, and the rest of the file is imported.

Let exports overlap by a week or two. An entry exported before it was paid out has a blank `payout_id`, and only a later
export that lists it again fills that in. Until then it is waiting, and so is a payout that may contain it.

An import can be removed again, for example if the file was read with the wrong date pattern. Everything is then as if the
file had never been sent. Records that other files also contain stay, with the decisions about them.

**Match.** The strongest evidence wins, and every match records why it was made:

1. a link made by a person
2. the same order number, charge id or payout id
3. a shortened payout id and the exact amount, first within the expected business days and otherwise reported as late
4. the exact amount within the expected days, or minutes for a sale and its charge
5. the only combination of two to four payouts or bank lines that adds up exactly
6. a shortened payout id that fits one payout only, although the amount differs

If two candidates are equally good, nothing is guessed. The case goes to review as ambiguous. The same happens if a bare
number or a shortened id points to one payout and the exact amount to another. A payment counts as missing only if the
other side's files cover the days on which it should have arrived. Until then it is waiting. A file covers the dates
from its first row to its last, and **Imports** lists the dates between files that none of them covers. If the processor's
file has no `payout_id`, only the bank statement can show that entries were not paid out.

**Review.** Each item shows both sides next to each other. You can link records by hand, accept a difference with a note,
or reopen it. If both sides of an ambiguity add up to the same amount, you can settle them as a group. Decisions survive
later imports. An accepted item opens again only if the records behind it change. A match can be undone, and it is then
not made again.

![Two equal sales and one charge without an order number, side by side, with the form for linking them](docs/discrepancy.png)

**Report.** For each month and currency: opening unreconciled, plus activity, equals closing unreconciled, split by cause.
The closing balance is worked out twice, once from the imported records and once from the matches, and the report says so
if the two differ.

![The report for a month: opening balance, activity, closing balance and what it consists of](docs/report.png)

Discrepancies, reports and rejected rows can be exported as CSV. Text that a spreadsheet would run as a formula is
neutralised.

## How it works

Java 21, Spring Boot 4.2, PostgreSQL 17. Pages are rendered on the server.

- `matching` is the core. It is plain Java without a database or framework: a ledger goes in, matches and discrepancies
  come out. Every record that takes part is in exactly one match per side, and each match's balance equals the sum of
  what explains it.
- `money` keeps amounts as whole minor units with a currency and its number of decimals (0 for JPY, 3 for KWD). There is
  no floating point, and adding two currencies is an error.
- `imports` loads a file into a staging table with `COPY` and compares it with what is known, in one transaction.
- `jobs` is a job table in PostgreSQL. Workers claim with `FOR UPDATE SKIP LOCKED`, hold a lease, and finish the job in
  the same transaction as its work, so a crash leaves nothing half done. Another worker takes over once the lease of 60
  seconds runs out. Failures are retried with growing delays, five times at most. A unique index allows only one
  reconciliation at a time.
- `reconciliation` always looks at the whole ledger, because deposits cross month ends. It writes only what changed, so
  running it again changes nothing. If it fails on a match, the pages name the records of that match, and the import that
  brought them can be removed.
- `review` and `report` read those results. `web` holds the pages.

### Access

There is one account. Its name and password come from `TRACKER_USER` and `TRACKER_PASSWORD`. Every page needs a sign-in,
and every change needs a CSRF token. The server listens on 127.0.0.1, and Compose publishes the port there only.
There is no TLS and no limit on sign-in attempts. If others should reach it, put it behind a reverse proxy that adds both.

### Limits

- One business and one processor. All bank lines in one currency are treated as one account.
- Processor amounts must be in the currency that is paid out. Conversions are flagged, not calculated.
- A shortened reference is recognised if its start is kept, with at least six characters and a digit. Digits that read as a
  date within a year of the booking date are not taken for a reference.
- The dates that a file covers are taken from its rows. If a statement has no line on its last days, those days count as not
  covered yet. If a business day lies between two files, it is covered by neither, even if nothing happened on it.
- Entries without a `payout_id` that match no bank line are taken to be in a reported payout if the payout report covers any
  of the five business days after them. They are then left out of the balance, and the monthly report shows how many there
  are. So if such a payout never arrives and is missing from the payout report too, nothing says so.
- If processor exports do not overlap, an entry that was still blank may be left out of the balance while its payout is
  counted with its other entries only. The closing balance is then wrong by that entry, and can be negative, until an export
  that lists the entry again is imported.
- Without a payout report, a payout counts as sent on the day of its last entry. If your processor holds money for a few
  days, add them to the days until a payout reaches the bank in Settings.
- Months cannot be locked. A file that arrives late can change an earlier month's report.
- Bank lines without an id are told apart by contents and count. If the same day is split over two files, and both hold an
  identical line, the second is taken for a repeat.
- An uploaded file may have up to 25 MB, and the files of one upload up to 200 MB together.
- Each reconciliation reads the whole ledger, so its time grows with the total number of records. See the numbers below.
  With the 1 GB that `compose.yaml` allows, about 1.7 million sales were too many. Raise `mem_limit` for a ledger of that size.

## Development

You need Java 21 and Docker. The tests start PostgreSQL in a container.

```sh
./mvnw verify
```

They include property tests on 10,000 random ledgers, which check among other things that no record is counted twice and
that totals are conserved. Others export 4,000 random businesses without a fault in incomplete ways, and check that nothing
is reported, and that a deposit is missed once it is taken away. Another test plays random sequences of imports, decisions
and removals against the database. After every step, reconciliation has to finish and every report has to tie out.

To run the application without Compose, start a PostgreSQL 17, set `DB_HOST`, `DB_PORT`, `DB_NAME`,
`DB_USER` and `DB_PASSWORD` as needed, and run `./mvnw spring-boot:run`.

### Throughput

One year of synthetic data: 50,000 sales, 51,000 processor entries, 365 payouts and 365 bank lines. Median and slowest of
five rounds, after one that is not counted.

| Step | Rows | Median, seconds | Slowest, seconds | Rows per second |
| --- | ---: | ---: | ---: | ---: |
| Import sales | 50,000 | 0.90 | 0.90 | 55,500 |
| Import processor entries | 51,000 | 1.10 | 1.29 | 46,400 |
| Import the sales again with one new row | 50,001 | 0.68 | 0.71 | 73,500 |
| Reconcile everything | 101,730 | 1.35 | 1.41 | 75,100 |
| Reconcile again without changes | 101,730 | 0.43 | 0.45 | 234,800 |

With 300,000 sales, a single round took 4.9 s to import the sales and 7.2 s to reconcile 606,730 records. The heap was
1 GB. Measured on 23 December 2026 on an Apple M6 with 12 cores and 32 GB, with PostgreSQL in a virtual machine and other
work running at the same time:

```sh
./mvnw test -DexcludedTestTags= -Dgroups=benchmark -Dtest=ThroughputBenchmark
```

`-Dbenchmark.sales` and `-Dbenchmark.rounds` change the size.

## Licence

[MIT](LICENSE)
