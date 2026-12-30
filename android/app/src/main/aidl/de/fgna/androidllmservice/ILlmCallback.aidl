package de.fgna.androidllmservice;

/** Oneway, so a client cannot hold up the service. Compatible with clients built from the older, synchronous file. */
oneway interface ILlmCallback {
    void onSuccess(String text, long initializationMillis, long generationMillis, boolean coldStart);
    void onError(String code, String message);
}
