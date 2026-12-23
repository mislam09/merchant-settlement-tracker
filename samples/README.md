# Synthetic sample files

Everything here is made up. "ExamplePay", the orders, the ids and the bank lines do not exist. The files describe a small
shop from 2 November to 18 December 2026 and contain every kind of problem that the tracker reports.

`generate.py` writes the files. It needs Python 3 (tested with 3.13) and always produces the same output.

Enter `EXAMPLEPAY` in Settings as the word that marks bank lines from the processor. The other settings can stay as they are.

| Item in review | What happened |
| --- | --- |
| Sale never charged | Order 1023 has no charge. |
| Charge without a sale | A charge names order WEB-7731, which the shop does not have. |
| Charged less than the sale | Order 1054 was 45.00 and 37.50 was charged. |
| Charged more than the sale | Order 1062 was 38.00 and 47.00 was charged. |
| Customer charged twice | Order 1070 has two charges of 18.40. |
| Returned more than was charged | A payment of 89.90 was refunded and then charged back as well. |
| Refund without a charge | A refund belongs to a charge from October, before the files start. |
| Gross, fee and net disagree | A net amount is 0.90 higher than gross less fee. |
| Several charges could fit | Two sales of 4.50 four minutes apart, and one charge without an order number. |
| Same reference, different currency | Order EU-204 was sold in EUR and charged in USD. |
| Processor has not paid out (2) | Charges of 1 and 2 December never appear in a payout. |
| Payout never reached the bank | The payout of 10 November is missing from the statement. |
| Deposit smaller than the payout | The bank kept 15.00. |
| Deposit larger than the payout | 20.00 more arrived than was sent. |
| Payout deposited twice | The bank booked one payout on two days. |
| Deposit outside the usual days | The payout of 20 November arrived on 2 December. |
| Payout differs from its entries | The processor held back 50.00 without an entry for it. |
| Bank line without a payout | A promotional credit of 75.00 that no payout explains. |
| Several deposits could fit | Two equal payouts in JPY, and two equal bank lines without a reference. |
| Same id, different contents | `synthetic-sales-resent.csv` repeats order 1240 with a new amount. |

The files also hold cases that must not raise an item: an ordinary return, a second charge that was refunded, a weekend's
payouts in one deposit, one payout in two deposits, shortened references, bank lines without any reference, cash sales,
and other bank activity. The December files of the processor and the bank overlap those of November. Four rows of the
November sales file are broken on purpose.
