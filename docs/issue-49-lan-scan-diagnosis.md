# LAN cover recognition: diagnosis for #49

The owner's exact selected scan profile, per-app grant, server response and model image capability have not been established. The screenshot and the previous LocalChat success do not establish them. No phone or authorized LAN endpoint is available in this checkout; the device failure has **not** been reproduced against that service/server. The fixes and synthetic regressions below must not be reported as proof that the owner's scan is resolved.

## Request comparison

Compared with upstream sources on 2026-12-31:

| Layer | Personal Library | LocalChat / service |
| --- | --- | --- |
| Routing | Saved, snapshotted profile from authorized Binder discovery; no fallback | LocalChat selects a discovered profile; the service checks the caller's grant again at execution |
| Binder | API 6 `generateStreamingWithImage`, selected profile, empty LAN model ID, prompt, read-only descriptor, null options | LocalChat uses the same method with null model ID (equivalent to empty); optional per-chat thinking override |
| Picture, before this fix | Original capture/import, including original dimensions and encoding | LocalChat sends an upright JPEG, longest edge 1536, quality 85 |
| Picture, after this fix | LAN requests use an upright JPEG at 1536/85; original retained for retry; temporary copy deleted on completion, failure or cancellation | Service detects JPEG/PNG/WebP from bytes, creates the base64 data URL and OpenAI image/text content; LAN input limit is 8 MiB |
| Response | Wait for terminal callback; complete success text goes to existing parsing and editable review | LocalChat also treats terminal success text as authoritative; service handles SSE and buffered responses |
| Thinking | Null options preserve the owner's setting | A service reasoning guard can return `GENERATION_FAILURE`; enabling Pictures is an owner assertion, not a model capability probe |

References: [LocalChat client](https://github.com/fgna/localchat/blob/main/app/src/main/java/de/fgna/localchat/LlmServiceClient.kt) (blob `be70d1d4794c28d02f05f04aa3e73e3921eb4fbe`), [picture preparation](https://github.com/fgna/localchat/blob/main/app/src/main/java/de/fgna/localchat/Pictures.kt) (blob `20da463d555884e01fbb626b2b1703577608f3c8`), [Binder entry](https://github.com/fgna/android-llm-service/blob/main/app/src/main/java/de/fgna/androidllmservice/LlmBinderService.kt) (blob `cc45b4a6bc9d9a0734d38e30e10a628142b87121`), [LAN transport](https://github.com/fgna/android-llm-service/blob/main/app/src/main/java/de/fgna/androidllmservice/LanInferenceProvider.kt) (blob `ac62b629eedd0d50c2d1323c4b909ca68a36730e`), [stream parsing](https://github.com/fgna/android-llm-service/blob/main/app/src/main/java/de/fgna/androidllmservice/ChatStream.kt) (blob `33defd0dc65e99b52fd0611ddf627732d19d58fc`).

## Confirmed defects and limits

The client combined `GENERATION_FAILURE` and `MODEL_CAPABILITY_MISMATCH`, hiding useful safe service diagnostics. It now distinguishes fixed HTTP status, server authentication, TLS, socket timeout, reasoning guard and unreadable stream messages. Only complete known message formats are recognized; arbitrary messages, URLs, response bodies, unknown codes and exception details are never echoed. Empty results and invalid book JSON retain separate existing errors. A service may still collapse a failure to a generic code/message; the client cannot recover missing information.

Unbounded original photos could exceed the service's documented LAN input limit. The bounded JPEG fixes that deterministic failure case; it is not evidence that size caused the owner's error. The synthetic fixture includes a decodable image exceeding 8 MiB, and verifies the actual descriptor bytes reaching the API, dimensions, selected route and final JSON. Local paths retain their original bytes. Authorization refusal, delayed completion, retry, cancellation, timeout, invalid output and review confirmation are covered by focused JVM/UI regressions. These use a simulated Binder service, not a live authorized LAN model.

## Upstream issue draft (publication pending)

GitHub issue creation was attempted but refused because the tool requires approval and the unattended run's approval policy is `never`. No upstream issue was created. Publish the following in `fgna/android-llm-service` and link it from `fgna/personal-library#49`:

**Title:** Distinguish LAN request-option rejection from model capability failures

Linked client report: fgna/personal-library#49.

`classifyLanHttpFailure` in `LanInferenceProvider.kt` matches any response containing `does not support`. For example, the synthetic HTTP 422 body `{"error":{"message":"This endpoint does not support chat_template_kwargs"}}` is classified as `MODEL_CAPABILITY_MISMATCH`, although the rejection concerns request options. This can cause an image client to recommend a different vision model incorrectly. This is a source-level diagnostic defect; it is not established as the cause of the owner's phone failure.

Please add targeted regressions and safe stable distinctions for request-option rejection versus image capability rejection, HTTP authentication/status, TLS/timeout, malformed output and reasoning guard termination. Preserve Binder API 6, exact selected profile routing and per-app grants. Return fixed codes or allowlisted structured diagnostics; never return addresses, tokens, response bodies, prompts or image content. Personal Library currently recognizes the service's fixed diagnostic messages without displaying arbitrary text.

## Remaining reproduction

To complete #49, a maintainer with the owner's phone/service must establish the saved scan profile and current Personal Library grant, then send a generated colored rectangle with a synthetic title through that profile using the shared API 6 request above. Compare LocalChat using the same profile/image and the same thinking setting. Record only service API version, request method, image format/dimensions/byte count, whether authorization succeeded, stable error code and the fixed safe diagnostic category/HTTP status. Do not retain or publish addresses, fingerprints, credentials, photos, catalog contents, prompts containing private data or raw server responses. Successful inference must end in the editable review without adding a book until confirmation.
