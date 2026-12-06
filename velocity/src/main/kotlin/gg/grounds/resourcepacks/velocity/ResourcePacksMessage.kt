package gg.grounds.resourcepacks.velocity

import gg.grounds.i18n.MessageKey

internal enum class ResourcePacksMessage(override val id: String) : MessageKey {
    PACKS_UNAVAILABLE("error.packs-unavailable"),
    PACKS_BUSY("error.packs-busy"),
    PACKS_FAILED("error.packs-failed"),
    PACKS_TIMED_OUT("error.packs-timed-out"),
}
