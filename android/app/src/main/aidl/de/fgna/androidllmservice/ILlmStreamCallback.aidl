package de.fgna.androidllmservice;

/** Incremental result callback. onToken carries text deltas; exactly one terminal call follows. */
oneway interface ILlmStreamCallback {
    void onToken(String delta);
    void onSuccess(
        String text,
        long initializationMillis,
        long generationMillis,
        boolean coldStart,
        String providerId,
        String modelName
    );
    void onError(String code, String message);
}
