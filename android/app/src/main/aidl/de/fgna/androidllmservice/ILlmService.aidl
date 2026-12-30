package de.fgna.androidllmservice;

import android.os.ParcelFileDescriptor;
import de.fgna.androidllmservice.ILlmCallback;
import de.fgna.androidllmservice.ILlmResultCallback;
import de.fgna.androidllmservice.ILlmStreamCallback;

interface ILlmService {
    boolean isModelReady();
    String getActiveModelName();
    void generate(String prompt, ILlmCallback callback);
    void generateWithImage(String prompt, in ParcelFileDescriptor image, ILlmCallback callback);

    String getProviderProfilesJson();
    void configureLanProvider(String baseUrl, String model);
    void generateWithProfile(String profileId, String prompt, ILlmCallback callback);
    void generateWithRequest(String requestId, String profileId, String prompt, ILlmCallback callback);
    boolean cancelRequest(String requestId);

    void generateWithRequestMetadata(
        String requestId,
        String profileId,
        String prompt,
        ILlmResultCallback callback
    );
    String getAgentCapabilitiesJson();
    void generateWithCapabilities(String requestId, String profileId, String prompt, String capabilitiesJson, ILlmResultCallback callback);
    void generateWithPublicQuery(String requestId, String profileId, String prompt, String capabilitiesJson, String publicQuery, ILlmResultCallback callback);

    // API version 2. Older services answer 0 here, so clients can detect support before
    // calling anything below. Append only; never reorder.
    int getApiVersion();
    String getModelsJson();
    // modelId is optional (null or empty = active model) and only valid for the on-device profile.
    void generateStreaming(String requestId, String profileId, String modelId, String prompt, ILlmStreamCallback callback);

    // API version 3. Streaming variant of generateWithCapabilities and generateWithPublicQuery;
    // publicQuery is required with the web capability and must be null without it.
    void generateAgentStreaming(String requestId, String profileId, String prompt, String capabilitiesJson, String publicQuery, ILlmStreamCallback callback);

    // API version 4. getAgentCapabilitiesJson for any agent; agents are the profiles with type "agent".
    String getAgentCapabilitiesForProfile(String profileId);

    // API version 5. generateStreaming with options for this request as a JSON object, or null:
    // "thinking" (boolean) overrides the owner's setting on profiles that list "thinking".
    void generateStreamingWithOptions(String requestId, String profileId, String modelId, String prompt, String optionsJson, ILlmStreamCallback callback);

    // API version 6. generateStreamingWithOptions with one JPEG, PNG or WebP picture, on profiles with "supportsImage".
    void generateStreamingWithImage(String requestId, String profileId, String modelId, String prompt, in ParcelFileDescriptor image, String optionsJson, ILlmStreamCallback callback);
}
