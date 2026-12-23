package io.github.mislam09.settlement.matching;

/**
 * Money passes two hand-overs, and each is reconciled on its own: the shop's sales against the
 * processor's charges, and the processor's payouts against the bank's deposits.
 */
public enum Leg {
    SALES, SETTLEMENT
}
