package com.triprush.offer.internal.application;

import com.triprush.offer.Money;

/** Validated supplier re-check response (PROJECT_PLAN 5.4). */
public sealed interface RecheckReply {
    record Available(Money price) implements RecheckReply {
    }

    record NoInventory() implements RecheckReply {
    }

    record RateRemoved() implements RecheckReply {
    }

    /** Explicit, contract-conforming 400 INVALID_SELECTION. */
    record InvalidSelection() implements RecheckReply {
    }

    record Failed(FailureKind kind) implements RecheckReply {
    }
}
