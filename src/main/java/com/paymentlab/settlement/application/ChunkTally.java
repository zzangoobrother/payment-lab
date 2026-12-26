package com.paymentlab.settlement.application;

/** 적재 청크 하나의 판정 건수. */
record ChunkTally(int inserted, int duplicates, int conflicts) {
}
