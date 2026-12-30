package de.fgna.library

/** Empty ID intentionally retains the legacy service-default behavior. */
internal data class ScanModelSelection(val id: String = "") {
    sealed interface Route {
        data object Legacy : Route
        data class Explicit(val profileId: String, val modelId: String) : Route
    }
    enum class Status { READY, OLD_API, NO_MODELS, MODEL_REMOVED, DEFAULT_NOT_READY }

    fun status(api: Int, availableIds: List<String>, defaultReady: Boolean): Status = when {
        id.isEmpty() && defaultReady -> Status.READY
        id.isEmpty() && api >= 2 && availableIds.isEmpty() -> Status.NO_MODELS
        id.isEmpty() -> Status.DEFAULT_NOT_READY
        api < 6 -> Status.OLD_API
        id !in availableIds -> Status.MODEL_REMOVED
        else -> Status.READY
    }

    fun route(api: Int, image: Boolean): Route {
        if (id.isEmpty()) return Route.Legacy
        require(api >= (if (image) 6 else 2)) { "OLD_API" }
        return Route.Explicit(PROFILE, id)
    }

    companion object {
        const val PREFERENCE_KEY = "book_scan_model_id"
        const val PROFILE = "on-device"
    }
}
