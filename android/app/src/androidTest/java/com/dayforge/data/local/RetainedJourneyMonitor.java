package com.dayforge.data.local;

/** Kotlin Any does not expose wait/notifyAll. Callers hold this same monitor. */
final class RetainedJourneyMonitor {
    void signalAll() {
        notifyAll();
    }

    void await(long millis, int nanos) throws InterruptedException {
        wait(millis, nanos);
    }
}
