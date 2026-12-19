package us.theworkmans.proseplow.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

/**
 * Links that appear in a model's answer. The app itself never opens a connection; a link can
 * only be handed to another app, and only after the user has seen the address and said so.
 */
object Links {

    private val OPENABLE_SCHEMES = setOf("http", "https", "mailto")

    /** True for the kinds of link another app may be asked to open: web addresses and mail, without control or bidi characters. */
    fun canOpen(uri: String): Boolean {
        if (containsControlOrBidi(uri)) return false
        return uri.substringBefore(':', missingDelimiterValue = "").lowercase() in OPENABLE_SCHEMES
    }

    /**
     * [uri] as shown in the confirmation dialog: Unicode bidirectional formatting characters and
     * control characters are written as `\uXXXX` escapes so they cannot disguise where the link
     * leads or break the layout.
     */
    fun displayText(uri: String): String {
        if (!containsControlOrBidi(uri)) return uri
        val out = StringBuilder(uri.length + 16)
        var index = 0
        while (index < uri.length) {
            val cp = uri.codePointAt(index)
            if (isControlOrBidi(cp)) {
                out.append("\\u%04X".format(cp))
            } else {
                out.appendCodePoint(cp)
            }
            index += Character.charCount(cp)
        }
        return out.toString()
    }

    private fun containsControlOrBidi(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            if (isControlOrBidi(cp)) return true
            index += Character.charCount(cp)
        }
        return false
    }

    private fun isControlOrBidi(cp: Int): Boolean =
        cp in 0x00..0x1F ||
            cp in 0x7F..0x9F ||
            cp == 0x061C ||
            cp == 0x200E ||
            cp == 0x200F ||
            cp in 0x202A..0x202E ||
            cp in 0x2066..0x2069

    /**
     * Hands [uri] to whichever app the phone opens such links with.
     *
     * @return false when it is not a link of a kind this app passes on, or no app took it.
     */
    fun open(context: Context, uri: String): Boolean {
        if (!canOpen(uri)) return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
