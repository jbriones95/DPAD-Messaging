package com.dpad.messaging.helpers

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.util.Log
import android.util.LruCache

/**
 * Resolves phone numbers to contact display names and photo URIs.
 * Uses an LruCache to avoid repeated ContentProvider queries.
 */
class ContactHelper(private val context: Context) {

    data class ContactInfo(
        val displayName: String,
        val photoUri: String = ""
    )

    private data class ContactQueryResult(
        val contact: ContactInfo?,
        val succeeded: Boolean
    )

    private data class DirectoryEntry(
        val displayName: String,
        val number: String,
        val digits: String,
        val photoUri: String
    )

    private val cache = LruCache<String, ContactInfo>(1024)
    private val misses = LruCache<String, Boolean>(1024)
    private val directoryLock = Any()

    @Volatile
    private var directory: List<DirectoryEntry>? = null

    /** Returns the best display name for a phone number, or the number itself if no contact found. */
    fun getDisplayName(phoneNumber: String): String {
        return resolve(phoneNumber)?.displayName ?: phoneNumber
    }

    /** Returns ContactInfo (name + photo URI) for a phone number, or null if unknown. */
    fun resolve(phoneNumber: String): ContactInfo? {
        if (phoneNumber.isBlank()) return null

        val digits = phoneNumber.filter { it.isDigit() }
        val cacheKey = digits.ifBlank { phoneNumber.trim() }
        val cached = cache.get(cacheKey)
        if (cached != null) return cached
        if (misses.get(cacheKey) == true) return null
        val projection = arrayOf(
            ContactsContract.PhoneLookup.DISPLAY_NAME,
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI
        )

        // Keep the original number first: some Contacts providers use the
        // leading '+' when matching synced E.164 numbers. The digit-only
        // form remains a fallback for providers that normalize numbers.
        val lookupNumbers = listOf(phoneNumber.trim(), digits).filter { it.isNotBlank() }.distinct()
        var providerResponded = false
        var result: ContactInfo? = null
        for (number in lookupNumbers) {
            val lookupResult = queryPhoneLookup(number, projection)
            providerResponded = providerResponded || lookupResult.succeeded
            if (lookupResult.contact != null) {
                result = lookupResult.contact
                break
            }

            val phoneResult = queryPhoneFilter(number, projection)
            providerResponded = providerResponded || phoneResult.succeeded
            if (phoneResult.contact != null) {
                result = phoneResult.contact
                break
            }
        }

        // Some Contacts providers don't normalize formatted numbers on lookup.
        // Fall back to the local phone-number directory so "(555) 123-4567"
        // still resolves when a message carries "5551234567" (or vice versa).
        val entries = if (result == null) loadDirectory() else null
        if (result == null && entries != null) {
            providerResponded = true
            result = findDirectoryMatch(entries, phoneNumber)?.let {
                ContactInfo(it.displayName, it.photoUri)
            }
        }
        val directoryResponded = result != null || entries != null

        if (result != null) {
            cache.put(cacheKey, result)
        } else if (providerResponded && directoryResponded) {
            // Cache only a confirmed no-match. If the provider failed, allow a
            // later conversation refresh to retry instead of pinning numbers.
            misses.put(cacheKey, true)
        }
        return result
    }

    private fun queryPhoneLookup(number: String, projection: Array<String>): ContactQueryResult {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number)
        )
        return queryContactInfo(uri, projection)
    }

    private fun queryPhoneFilter(number: String, projection: Array<String>): ContactQueryResult {
        val uri = Uri.withAppendedPath(
            Phone.CONTENT_FILTER_URI,
            Uri.encode(number)
        )
        return queryContactInfo(uri, projection)
    }

    private fun queryContactInfo(uri: Uri, projection: Array<String>): ContactQueryResult {
        return try {
            val cursor = context.contentResolver.query(uri, projection, null, null, null)
                ?: return ContactQueryResult(null, succeeded = false)
            cursor.use {
                if (!it.moveToFirst()) return ContactQueryResult(null, succeeded = true)
                val name = it.getString(0)
                    ?.takeIf(String::isNotBlank)
                    ?: return ContactQueryResult(null, succeeded = true)
                ContactQueryResult(
                    ContactInfo(name, it.getString(1) ?: ""),
                    succeeded = true
                )
            }
        } catch (e: Exception) {
            // A few device contact providers reject the photo column on lookup
            // URIs. Retry the name alone so names still resolve without photos.
            Log.w("DPAD_MSG", "Contact lookup failed for URI $uri; retrying name only", e)
            try {
                val cursor = context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null
                ) ?: return ContactQueryResult(null, succeeded = false)
                cursor.use {
                    if (!it.moveToFirst()) return ContactQueryResult(null, succeeded = true)
                    val name = it.getString(0)
                        ?.takeIf(String::isNotBlank)
                        ?: return ContactQueryResult(null, succeeded = true)
                    ContactQueryResult(ContactInfo(name), succeeded = true)
                }
            } catch (fallbackException: Exception) {
                Log.w("DPAD_MSG", "Name-only contact lookup failed for URI $uri", fallbackException)
                ContactQueryResult(null, succeeded = false)
            }
        }
    }

    private fun loadDirectory(): List<DirectoryEntry>? {
        directory?.let { return it }
        synchronized(directoryLock) {
            directory?.let { return it }
            val loaded = queryDirectory()
            if (loaded != null) directory = loaded
            return loaded
        }
    }

    private fun queryDirectory(): List<DirectoryEntry>? {
        val projections = listOf(
            arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.PHOTO_THUMBNAIL_URI),
            arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER)
        )
        for (projection in projections) {
            try {
                val cursor = context.contentResolver.query(
                    Phone.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${Phone.DISPLAY_NAME} ASC"
                ) ?: continue
                cursor.use {
                    val nameIndex = it.getColumnIndex(Phone.DISPLAY_NAME)
                    val numberIndex = it.getColumnIndex(Phone.NUMBER)
                    val photoIndex = if (projection.size > 2) it.getColumnIndex(Phone.PHOTO_THUMBNAIL_URI) else -1
                    if (nameIndex < 0 || numberIndex < 0) return emptyList()
                    val entries = ArrayList<DirectoryEntry>()
                    while (it.moveToNext()) {
                        val name = it.getString(nameIndex)?.trim().orEmpty()
                        val number = it.getString(numberIndex)?.trim().orEmpty()
                        val digits = number.filter(Char::isDigit)
                        if (name.isBlank() || digits.isBlank()) continue
                        entries.add(
                            DirectoryEntry(
                                displayName = name,
                                number = number,
                                digits = digits,
                                photoUri = if (photoIndex >= 0) it.getString(photoIndex) ?: "" else ""
                            )
                        )
                    }
                    return entries
                }
            } catch (e: Exception) {
                Log.w("DPAD_MSG", "Contact directory query failed", e)
            }
        }
        return null
    }

    private fun findDirectoryMatch(entries: List<DirectoryEntry>, phoneNumber: String): DirectoryEntry? {
        val digits = phoneNumber.filter { it.isDigit() }
        if (digits.isNotEmpty()) {
            entries.firstOrNull { it.digits == digits }?.let { return it }
        }
        return entries.firstOrNull { numberEquivalent(digits, phoneNumber, it) }
    }

    private fun numberEquivalent(queryDigits: String, queryNumber: String, entry: DirectoryEntry): Boolean {
        if (queryDigits.isNotEmpty() && entry.digits.isNotEmpty()) {
            if (queryDigits == entry.digits) return true
            if (queryDigits.length >= 10 && entry.digits.length >= 10 &&
                queryDigits.takeLast(10) == entry.digits.takeLast(10)
            ) return true
            if (queryDigits.length >= 7 && entry.digits.length >= 7 &&
                queryDigits.takeLast(7) == entry.digits.takeLast(7)
            ) return true
        }
        return PhoneNumberMatcher.equivalent(queryNumber, entry.number)
    }

    private fun numberMatchesQuery(entryDigits: String, queryDigits: String): Boolean {
        if (entryDigits.isBlank() || queryDigits.isBlank()) return false
        if (entryDigits.contains(queryDigits)) return true
        if (queryDigits.length >= 10 && entryDigits.length >= 10 &&
            queryDigits.takeLast(10) == entryDigits.takeLast(10)
        ) return true
        if (queryDigits.length >= 7 && entryDigits.length >= 7 &&
            queryDigits.takeLast(7) == entryDigits.takeLast(7)
        ) return true
        return false
    }

    private fun matchScore(entry: DirectoryEntry, query: String, queryDigits: String): Int? {
        val name = entry.displayName.lowercase()
        val lowerQuery = query.lowercase()
        val nameScore = when {
            name == lowerQuery -> 0
            name.startsWith(lowerQuery) -> 1
            name.contains(lowerQuery) -> 3
            else -> null
        }
        val numberScore = when {
            queryDigits.isBlank() -> null
            entry.digits == queryDigits -> 0
            entry.digits.startsWith(queryDigits) -> 1
            numberMatchesQuery(entry.digits, queryDigits) -> 2
            entry.number.contains(query, ignoreCase = true) -> 3
            else -> null
        }
        return listOfNotNull(nameScore, numberScore).minOrNull()
    }

    fun clearCache() {
        cache.evictAll()
        misses.evictAll()
        synchronized(directoryLock) {
            directory = null
        }
    }

    data class ContactSuggestion(
        val displayName: String,
        val phoneNumber: String
    )

    /**
     * Returns up to [limit] contacts whose name or number contains [query],
     * ignoring dashes/spaces/country-prefix formatting in phone numbers.
     * Intended for type-ahead suggestions; does NOT cache results.
     */
    fun search(query: String, limit: Int = 5): List<ContactSuggestion> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val entries = loadDirectory() ?: return searchSqlFallback(trimmed, limit)
        val queryDigits = trimmed.filter(Char::isDigit)
        val scored = entries.mapNotNull { entry ->
            matchScore(entry, trimmed, queryDigits)?.let { entry to it }
        }.sortedWith(
            compareBy<Pair<DirectoryEntry, Int>> { it.second }
                .thenBy { it.first.displayName.lowercase() }
        )
        val seenNumbers = mutableSetOf<String>()
        val results = mutableListOf<ContactSuggestion>()
        for ((entry, _) in scored) {
            val key = entry.digits.ifBlank { entry.number.replace(Regex("\\s+"), "") }
            if (!seenNumbers.add(key)) continue
            results.add(
                ContactSuggestion(
                    displayName = entry.displayName,
                    phoneNumber = entry.number.replace(Regex("\\s+"), "")
                )
            )
            if (results.size >= limit) break
        }
        return results
    }

    private fun searchSqlFallback(query: String, limit: Int): List<ContactSuggestion> {
        val likeQuery = "%$query%"
        val projection = arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER)
        val selection = "${Phone.DISPLAY_NAME} LIKE ? OR ${Phone.NUMBER} LIKE ?"
        val selectionArgs = arrayOf(likeQuery, likeQuery)
        val sortOrder = "${Phone.DISPLAY_NAME} ASC"
        return try {
            context.contentResolver.query(
                Phone.CONTENT_URI, projection, selection, selectionArgs, sortOrder
            )?.use { cursor ->
                val results = mutableListOf<ContactSuggestion>()
                val seenNumbers = mutableSetOf<String>()
                while (cursor.moveToNext() && results.size < limit) {
                    val name = cursor.getString(0) ?: continue
                    val number = cursor.getString(1)?.replace("\\s".toRegex(), "") ?: continue
                    if (seenNumbers.add(number)) {
                        results.add(ContactSuggestion(name, number))
                    }
                }
                results
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}
