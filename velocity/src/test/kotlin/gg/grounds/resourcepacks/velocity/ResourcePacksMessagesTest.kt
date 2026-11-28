package gg.grounds.resourcepacks.velocity

import gg.grounds.i18n.Translations
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import net.kyori.adventure.text.Component

class ResourcePacksMessagesTest {
    private val messages =
        Translations.forBundle("gg.grounds.resourcepacks.messages", javaClass.classLoader)

    @Test
    fun `unavailable disconnect remains unprefixed in English and German`() {
        assertEquals(
            Component.text(
                "You cannot load your resource packs right now. Please try again shortly."
            ),
            messages.render(ResourcePacksMessage.PACKS_UNAVAILABLE, Locale.ENGLISH),
        )
        assertEquals(
            Component.text(
                "Du kannst deine Ressourcenpakete gerade nicht laden. Versuch es gleich noch einmal."
            ),
            messages.render(ResourcePacksMessage.PACKS_UNAVAILABLE, Locale.GERMAN),
        )
    }
}
