package de.fgna.library

internal data class ScanProviderProfile(
    val id: String,
    val ready: Boolean,
    val supportsText: Boolean,
    val supportsImage: Boolean,
    val agent: Boolean,
)

/** Empty local ID retains the legacy service-default behavior. */
internal data class ScanModelSelection(
    val id: String = "",
    val profileId: String = PROFILE,
    val textProfileId: String = "",
) {
    val explicit: Boolean get() = id.isNotEmpty() || profileId != PROFILE || textProfileId.isNotEmpty()

    sealed interface Route {
        data object Legacy : Route
        data class Explicit(val profileId: String, val modelId: String) : Route
        data class Agent(val profileId: String) : Route
    }
    enum class Status { READY, OLD_API, NO_MODELS, MODEL_REMOVED, DEFAULT_NOT_READY, PROFILE_REMOVED, PROFILE_NOT_READY, IMAGE_UNSUPPORTED, TEXT_UNSUPPORTED }

    fun status(api: Int, availableIds: List<String>, defaultReady: Boolean): Status = when {
        id.isEmpty() && defaultReady -> Status.READY
        id.isEmpty() && api >= 2 && availableIds.isEmpty() -> Status.NO_MODELS
        id.isEmpty() -> Status.DEFAULT_NOT_READY
        api < 6 -> Status.OLD_API
        id !in availableIds -> Status.MODEL_REMOVED
        else -> Status.READY
    }

    fun profileStatus(api: Int, profile: String, image: Boolean, profiles: List<ScanProviderProfile>): Status {
        if (api < (if (image) 6 else 2)) return Status.OLD_API
        val selected = profiles.firstOrNull { it.id == profile } ?: return Status.PROFILE_REMOVED
        if (image && (selected.agent || !selected.supportsImage)) return Status.IMAGE_UNSUPPORTED
        if (!selected.supportsText) return Status.TEXT_UNSUPPORTED
        if (selected.agent && api < 3) return Status.OLD_API
        if (!selected.ready) return Status.PROFILE_NOT_READY
        return Status.READY
    }

    fun route(api: Int, image: Boolean, profiles: List<ScanProviderProfile> = emptyList()): Route {
        val target = if (!image && textProfileId.isNotEmpty()) textProfileId else profileId
        val modelId = if (!image && textProfileId.isNotEmpty()) "" else id
        if (target == PROFILE) {
            if (modelId.isEmpty()) return Route.Legacy
            require(api >= (if (image) 6 else 2)) { "OLD_API" }
            return Route.Explicit(PROFILE, modelId)
        }
        val state = profileStatus(api, target, image, profiles)
        require(state == Status.READY) { state.name }
        return if (profiles.first { it.id == target }.agent) Route.Agent(target)
        else Route.Explicit(target, "")
    }

    companion object {
        const val PREFERENCE_KEY = "book_scan_model_id"
        const val PROFILE_KEY = "book_scan_profile_id"
        const val TEXT_PROFILE_KEY = "book_text_profile_id"
        const val PROFILE = "on-device"
    }
}
