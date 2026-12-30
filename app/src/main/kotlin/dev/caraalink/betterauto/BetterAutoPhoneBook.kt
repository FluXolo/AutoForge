package dev.caraalink.betterauto

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

data class RecentCallEntry(
    val id: Long,
    val name: String,
    val number: String,
    val type: Int,
    val dateMs: Long,
) {
    fun typeBadge(): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "IN"
        CallLog.Calls.OUTGOING_TYPE -> "OUT"
        CallLog.Calls.MISSED_TYPE -> "MISSED"
        else -> "CALL"
    }
}

data class PhoneContactEntry(
    val name: String,
    val number: String,
) {
    val initial: Char
        get() = name.firstOrNull()?.uppercaseChar()?.takeIf { it in 'A'..'Z' } ?: '#'
}

/**
 * Full Phonebook & Recents provider for BetterAuto Cockpit (opt-in `READ_CONTACTS` /
 * `READ_CALL_LOG`, degrading gracefully to saved Quick-Dial Favorites when not granted).
 */
object BetterAutoPhoneBook {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AF-PhoneBook").apply { isDaemon = true }
    }

    private val _recents = MutableStateFlow<List<RecentCallEntry>>(emptyList())
    val recents: StateFlow<List<RecentCallEntry>> = _recents.asStateFlow()

    private val _contacts = MutableStateFlow<List<PhoneContactEntry>>(emptyList())
    val contacts: StateFlow<List<PhoneContactEntry>> = _contacts.asStateFlow()

    fun hasContactsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    fun hasCallLogPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    fun isInActiveCall(context: Context): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        return am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    fun toggleMicMute(context: Context): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val next = !am.isMicrophoneMute
        runCatching { am.isMicrophoneMute = next }
        return next
    }

    fun refreshAsync(context: Context) {
        val app = context.applicationContext
        executor.execute {
            if (hasCallLogPermission(app)) {
                _recents.value = runCatching { loadCallLog(app) }.getOrDefault(emptyList())
            }
            if (hasContactsPermission(app)) {
                _contacts.value = runCatching { loadContacts(app) }.getOrDefault(emptyList())
            }
        }
    }

    fun findBestContact(context: Context, spokenName: String): QuickDialContact? {
        val q = spokenName.trim().lowercase()
        if (q.isEmpty()) return null
        val fav = BetterAutoState.loadFavorites(context).firstOrNull {
            it.name.lowercase().contains(q) || q.contains(it.name.lowercase())
        }
        if (fav != null) return fav
        val fromBook = _contacts.value.firstOrNull {
            it.name.lowercase().contains(q) || q.contains(it.name.lowercase())
        } ?: if (hasContactsPermission(context)) {
            runCatching { loadContacts(context) }.getOrDefault(emptyList())
                .also { _contacts.value = it }
                .firstOrNull { it.name.lowercase().contains(q) }
        } else {
            null
        }
        return fromBook?.let { QuickDialContact(it.name, it.number) }
    }

    private fun loadCallLog(context: Context): List<RecentCallEntry> {
        val out = ArrayList<RecentCallEntry>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
        )
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            val seenNumbers = HashSet<String>()
            while (c.moveToNext() && out.size < 25) {
                val number = c.getString(2)?.trim().orEmpty()
                if (number.isEmpty() || !seenNumbers.add(number)) continue
                val name = c.getString(1)?.trim().orEmpty().ifBlank { number }
                out.add(
                    RecentCallEntry(
                        id = c.getLong(0),
                        name = name,
                        number = number,
                        type = c.getInt(3),
                        dateMs = c.getLong(4),
                    ),
                )
            }
        }
        return out
    }

    private fun loadContacts(context: Context): List<PhoneContactEntry> {
        val out = ArrayList<PhoneContactEntry>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC",
        )?.use { c ->
            val seen = HashSet<String>()
            while (c.moveToNext() && out.size < 250) {
                val name = c.getString(0)?.trim().orEmpty()
                val num = c.getString(1)?.trim().orEmpty()
                if (name.isEmpty() || num.isEmpty()) continue
                val key = "${name.lowercase()}|${num.filter { it.isDigit() }}"
                if (seen.add(key)) out.add(PhoneContactEntry(name, num))
            }
        }
        return out
    }
}
