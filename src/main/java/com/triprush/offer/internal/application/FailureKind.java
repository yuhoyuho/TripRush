package com.triprush.offer.internal.application;

/** Why a supplier attempt produced no usable answer. BUDGET_EXHAUSTED means the deadline passed after the call began. */
public enum FailureKind { POOL_TIMEOUT, CONNECT, TIMEOUT, IO, HTTP_STATUS, CONTRACT_VIOLATION, BUDGET_EXHAUSTED }
