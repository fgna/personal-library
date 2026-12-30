package de.fgna.androidllmservice;

/** Oneway, so a client cannot hold up the service. Compatible with clients built from the older, synchronous file. */
oneway interface ILlmResultCallback {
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
