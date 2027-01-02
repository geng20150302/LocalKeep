package app.localkeep

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.DocumentsContract
import java.io.OutputStreamWriter
import java.util.Locale

/** User-initiated vCard 3.0 export/import. */
object ContactsBackupEngine {
    data class ExportResult(val contacts: Int, val bytes: Long)
    data class ImportResult(val imported: Int, val skippedDuplicates: Int, val failed: Int)

    private const val MAX_VCARD_BYTES = 32L * 1024 * 1024
    private const val MAX_CONTACTS = 50_000

    fun exportVCard(context: Context, destination: Uri, onProgress: (Int, Int) -> Unit = { _, _ -> }): ExportResult {
        val resolver = context.contentResolver
        var count = 0
        var bytes = 0L
        try {
            val output = resolver.openOutputStream(destination, "w") ?: error("无法创建联系人备份文件")
            OutputStreamWriter(output, Charsets.UTF_8).buffered().use { writer ->
                val projection = arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                resolver.query(ContactsContract.Contacts.CONTENT_URI, projection, null, null,
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY + " COLLATE LOCALIZED ASC")?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
                    val nameIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                    val total = cursor.count.coerceAtMost(MAX_CONTACTS)
                    onProgress(0, total)
                    while (cursor.moveToNext()) {
                        require(count < MAX_CONTACTS) { "联系人数量超过安全上限" }
                        val card = exportOne(resolver, cursor.getLong(idIndex), cursor.getString(nameIndex).orEmpty())
                        val cardBytes = card.toByteArray(Charsets.UTF_8).size
                        require(bytes + cardBytes <= MAX_VCARD_BYTES) { "联系人导出超过 32 MB 安全上限" }
                        writer.write(card)
                        bytes += cardBytes
                        count++
                        onProgress(count, total)
                    }
                } ?: error("无法读取联系人数据库")
            }
            return ExportResult(count, bytes)
        } catch (error: Exception) {
            // Best effort: remove a truncated file so it cannot be mistaken for a valid backup.
            val deleted = runCatching { DocumentsContract.deleteDocument(resolver, destination) }.getOrDefault(false)
            if (!deleted) runCatching { resolver.delete(destination, null, null) }
            if (error is java.util.concurrent.CancellationException) throw error
            throw IllegalStateException(
                if (deleted) "导出中断，已清理不完整文件：${error.message ?: error.javaClass.simpleName}"
                else "导出中断；系统文件提供方可能保留了不完整文件，请手动删除：${error.message ?: error.javaClass.simpleName}",
                error
            )
        }
    }

    private fun exportOne(resolver: ContentResolver, contactId: Long, displayName: String): String {
        val lines = mutableListOf("BEGIN:VCARD", "VERSION:3.0", "FN:${escape(displayName.ifBlank { "Unnamed contact" })}")
        val projection = arrayOf(ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1,
            ContactsContract.Data.DATA2, ContactsContract.Data.DATA3, ContactsContract.Data.DATA4,
            ContactsContract.Data.DATA5, ContactsContract.Data.DATA6,
            ContactsContract.Data.DATA7, ContactsContract.Data.DATA8, ContactsContract.Data.DATA9)
        val dataCursor = resolver.query(ContactsContract.Data.CONTENT_URI, projection,
            ContactsContract.Data.CONTACT_ID + "=?", arrayOf(contactId.toString()), null)
            ?: error("无法读取联系人详细字段")
        dataCursor.use { cursor ->
            val mimeIndex = cursor.getColumnIndexOrThrow(ContactsContract.Data.MIMETYPE)
            val d1 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA1)
            val d2 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA2)
            val d3 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA3)
            val d4 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA4)
            val d5 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA5)
            val d6 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA6)
            val d7 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA7)
            val d8 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA8)
            val d9 = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA9)
            while (cursor.moveToNext()) {
                val mime = cursor.getString(mimeIndex)
                val value = cursor.getString(d1).orEmpty()
                when (mime) {
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                        lines += "N:${escape(cursor.getString(d3).orEmpty())};${escape(cursor.getString(d2).orEmpty())};${escape(cursor.getString(d5).orEmpty())};;"
                        val phoneticFamily = cursor.getString(d9).orEmpty()
                        val phoneticGiven = cursor.getString(d7).orEmpty()
                        val phoneticMiddle = cursor.getString(d8).orEmpty()
                        if (phoneticFamily.isNotBlank() || phoneticGiven.isNotBlank() || phoneticMiddle.isNotBlank()) {
                            lines += "X-LOCALKEEP-PHONETIC-N:${escape(phoneticFamily)};${escape(phoneticGiven)};${escape(phoneticMiddle)}"
                        }
                    }
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                        if (value.isNotBlank()) {
                            val type = phoneTypeToVCard(cursor.getInt(d2))
                            lines += "TEL;TYPE=$type:${escape(value)}"
                        }
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                        if (value.isNotBlank()) {
                            val type = emailTypeToVCard(cursor.getInt(d2))
                            lines += "EMAIL;TYPE=INTERNET,$type:${escape(value)}"
                        }
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        if (value.isNotBlank()) lines += "ORG:${escape(value)}"
                        val title = cursor.getString(d4).orEmpty()
                        if (title.isNotBlank()) lines += "TITLE:${escape(title)}"
                    }
                    ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE ->
                        if (value.isNotBlank()) lines += "NICKNAME:${escape(value)}"
                    ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE ->
                        if (value.isNotBlank()) lines += "URL:${escape(value)}"
                    ContactsContract.CommonDataKinds.Im.CONTENT_ITEM_TYPE -> if (value.isNotBlank()) {
                        val protocol = cursor.getInt(d5)
                        val protocolName = if (protocol == ContactsContract.CommonDataKinds.Im.PROTOCOL_CUSTOM)
                            cursor.getString(d6).orEmpty().ifBlank { "CUSTOM" }
                        else imProtocolToName(protocol)
                        lines += "X-LOCALKEEP-IM;PROTOCOL=${escape(protocolName)}:${escape(value)}"
                    }
                    ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE ->
                        if (value.isNotBlank()) lines += "NOTE:${escape(value)}"
                    ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE -> {
                        if (!cursor.isNull(d1)) {
                            val groupId = cursor.getLong(d1)
                            val groupCursor = resolver.query(
                                ContactsContract.Groups.CONTENT_URI,
                                arrayOf(ContactsContract.Groups.TITLE),
                                ContactsContract.Groups._ID + "=?",
                                arrayOf(groupId.toString()),
                                null
                            ) ?: error("无法读取联系人群组名称")
                            groupCursor.use { groups ->
                                if (groups.moveToFirst()) {
                                    val title = groups.getString(0).orEmpty()
                                    if (title.isNotBlank()) lines += "CATEGORIES:${escape(title)}"
                                } else {
                                    error("联系人群组不存在，无法完整导出")
                                }
                            }
                        }
                    }
                }
            }
        }
        lines += "END:VCARD"
        return lines.flatMap(::foldLine).joinToString("\r\n", postfix = "\r\n")
    }

    /** RFC 2425/2426 content-line folding: at most 75 UTF-8 octets per physical line. */
    private fun foldLine(line: String): List<String> {
        val result = mutableListOf<String>()
        var current = StringBuilder()
        var octets = 0
        var index = 0
        while (index < line.length) {
            val codePoint = line.codePointAt(index)
            val piece = String(Character.toChars(codePoint))
            val size = piece.toByteArray(Charsets.UTF_8).size
            if (octets + size > 75 && current.isNotEmpty()) {
                result += current.toString()
                current = StringBuilder(" ")
                octets = 1
            }
            current.append(piece)
            octets += size
            index += Character.charCount(codePoint)
        }
        result += current.toString()
        return result
    }

    fun importVCard(context: Context, source: Uri, onProgress: (Int, Int) -> Unit = { _, _ -> }): ImportResult {
        val raw = context.contentResolver.openInputStream(source)?.use { stream ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                require(total <= MAX_VCARD_BYTES) { "联系人备份超过 32 MB 安全上限" }
                output.write(buffer, 0, read)
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            decoder.decode(java.nio.ByteBuffer.wrap(output.toByteArray())).toString()
        } ?: error("无法读取联系人备份文件")
        val cards = parseCards(raw)
        require(cards.isNotEmpty()) { "文件中没有可导入的联系人" }
        require(cards.size <= MAX_CONTACTS) { "联系人数量超过安全上限" }
        val resolver = context.contentResolver
        val known = existingKeys(resolver)
        var imported = 0
        var skipped = 0
        var failed = 0
        onProgress(0, cards.size)
        cards.forEachIndexed { index, card ->
            val keys = (card.phones.map { "p:" + normalize(it.first) } +
                card.emails.map { "e:" + it.first.trim().lowercase(Locale.ROOT) })
                .filter { it.length > 2 }
                .ifEmpty {
                    val name = normalizeText(card.formattedName.ifBlank {
                        listOf(card.given, card.middle, card.family).filter { it.isNotBlank() }.joinToString(" ")
                    })
                    if (name.isBlank()) emptyList() else listOf(
                        "n:$name|o:${normalizeText(card.organization)}|t:${normalizeText(card.title)}"
                    )
                }
            if (keys.any { it in known }) {
                skipped++
            } else {
                // Create any missing local groups in the same provider batch as the
                // contact and membership rows. A failed contact insert must not leave
                // an orphaned empty group behind.
                val operations = buildOperations(resolver, card)
                if (operations.size <= 1) {
                    skipped++
                } else {
                    try {
                        resolver.applyBatch(ContactsContract.AUTHORITY, operations)
                        known.addAll(keys)
                        imported++
                    } catch (error: SecurityException) {
                        throw error
                    } catch (error: java.util.concurrent.CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        failed++
                    }
                }
            }
            onProgress(index + 1, cards.size)
        }
        return ImportResult(imported, skipped, failed)
    }

    private data class VCard(
        var formattedName: String = "",
        var family: String = "",
        var given: String = "",
        var middle: String = "",
        val phones: MutableList<Pair<String, Int>> = mutableListOf(),
        val emails: MutableList<Pair<String, Int>> = mutableListOf(),
        var organization: String = "",
        var title: String = "",
        var nickname: String = "",
        var website: String = "",
        var phoneticFamily: String = "",
        var phoneticGiven: String = "",
        var phoneticMiddle: String = "",
        val imAccounts: MutableList<Pair<String, String>> = mutableListOf(),
        var note: String = "",
        val groups: MutableList<String> = mutableListOf()
    )

    private fun parseCards(text: String): List<VCard> {
        val unfolded = text.removePrefix("\uFEFF").replace(Regex("\\r\\n[ \\t]|\\n[ \\t]|\\r[ \\t]"), "")
        var sawCard = false
        val cards = mutableListOf<VCard>()
        var current: VCard? = null
        unfolded.lineSequence().forEach { line ->
            when {
                line.equals("BEGIN:VCARD", true) -> {
                    require(current == null) { "vCard 嵌套格式无效" }
                    current = VCard()
                    sawCard = true
                }
                line.equals("END:VCARD", true) -> {
                    require(current != null) { "vCard 缺少 BEGIN:VCARD" }
                    current?.let { card ->
                        if (card.formattedName.isBlank()) {
                            card.formattedName = listOf(card.given, card.middle, card.family).filter { it.isNotBlank() }.joinToString(" ")
                        }
                        if (card.formattedName.isNotBlank() || card.phones.isNotEmpty() || card.emails.isNotEmpty() ||
                            card.organization.isNotBlank() || card.title.isNotBlank() || card.nickname.isNotBlank() ||
                            card.website.isNotBlank() || card.note.isNotBlank() || card.imAccounts.isNotEmpty() ||
                            card.phoneticGiven.isNotBlank() || card.phoneticMiddle.isNotBlank() ||
                            card.phoneticFamily.isNotBlank()) cards += card
                    }
                    current = null
                }
                current != null -> {
                    val colon = line.indexOf(':')
                    require(colon > 0) { "vCard 字段格式无效" }
                    val header = line.substring(0, colon)
                    require(!header.contains("ENCODING=QUOTED-PRINTABLE", true)) {
                        "暂不支持 quoted-printable 编码的 vCard 字段，请先转换为 UTF-8 vCard"
                    }
                    val charsetParameter = Regex("CHARSET=([^;:]+)", RegexOption.IGNORE_CASE)
                        .find(header)?.groupValues?.getOrNull(1)
                    require(charsetParameter == null || charsetParameter.equals("UTF-8", true)) {
                        "暂不支持非 UTF-8 字符集的 vCard 字段"
                    }
                    val property = header.substringBefore(';').uppercase(Locale.ROOT)
                    val rawValue = line.substring(colon + 1)
                    val value = unescape(rawValue)
                    when (property) {
                        "FN" -> current!!.formattedName = value
                        "N" -> {
                            val parts = splitEscaped(rawValue, ';')
                            current!!.family = parts.getOrNull(0)?.let(::unescape).orEmpty()
                            current!!.given = parts.getOrNull(1)?.let(::unescape).orEmpty()
                            current!!.middle = parts.getOrNull(2)?.let(::unescape).orEmpty()
                        }
                        "TEL" -> if (value.isNotBlank()) current!!.phones += (value to phoneTypeFromVCard(header))
                        "EMAIL" -> if (value.isNotBlank()) current!!.emails += (value to emailTypeFromVCard(header))
                        "ORG" -> current!!.organization = splitEscaped(rawValue, ';').firstOrNull()?.let(::unescape).orEmpty()
                        "TITLE" -> current!!.title = value
                        "NICKNAME" -> current!!.nickname = value
                        "URL" -> current!!.website = value
                        "X-LOCALKEEP-PHONETIC-N" -> {
                            val parts = splitEscaped(rawValue, ';')
                            current!!.phoneticFamily = parts.getOrNull(0)?.let(::unescape).orEmpty()
                            current!!.phoneticGiven = parts.getOrNull(1)?.let(::unescape).orEmpty()
                            current!!.phoneticMiddle = parts.getOrNull(2)?.let(::unescape).orEmpty()
                        }
                        "X-LOCALKEEP-IM" -> {
                            val protocol = Regex("(?:^|;)PROTOCOL=([^;:]+)", RegexOption.IGNORE_CASE)
                                .find(header)?.groupValues?.getOrNull(1)?.let(::unescape).orEmpty()
                            if (value.isNotBlank()) current!!.imAccounts += (protocol to value)
                        }
                        "NOTE" -> current!!.note = value
                        "CATEGORIES" -> splitEscaped(rawValue, ',').map(::unescape)
                            .map(String::trim).filter(String::isNotBlank)
                            .forEach { title -> if (title !in current!!.groups) current!!.groups += title }
                    }
                }
            }
        }
        require(current == null) { "vCard 缺少 END:VCARD" }
        require(sawCard) { "文件中没有有效的 BEGIN:VCARD" }
        return cards
    }

    private fun buildOperations(
        resolver: ContentResolver,
        card: VCard
    ): ArrayList<ContentProviderOperation> {
        val ops = arrayListOf<ContentProviderOperation>()

        // Resolve existing local groups first. Missing groups are inserted into this same
        // batch and referenced by operation index, making group + contact creation atomic.
        data class GroupRef(val id: Long? = null, val backReference: Int? = null)
        val groupRefs = card.groups.distinct().mapNotNull { title ->
            val normalized = title.trim()
            if (normalized.isBlank()) return@mapNotNull null
            val existingId = resolver.query(
                ContactsContract.Groups.CONTENT_URI,
                arrayOf(ContactsContract.Groups._ID),
                ContactsContract.Groups.TITLE + "=? AND " +
                    ContactsContract.Groups.ACCOUNT_NAME + " IS NULL AND " +
                    ContactsContract.Groups.ACCOUNT_TYPE + " IS NULL",
                arrayOf(normalized),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            } ?: run {
                // A null cursor is a provider failure, not evidence that the group is absent.
                val cursor = resolver.query(
                    ContactsContract.Groups.CONTENT_URI,
                    arrayOf(ContactsContract.Groups._ID),
                    ContactsContract.Groups.TITLE + "=? AND " +
                        ContactsContract.Groups.ACCOUNT_NAME + " IS NULL AND " +
                        ContactsContract.Groups.ACCOUNT_TYPE + " IS NULL",
                    arrayOf(normalized),
                    null
                ) ?: error("无法读取联系人群组")
                cursor.close()
                null
            }
            if (existingId != null) {
                GroupRef(id = existingId)
            } else {
                val index = ops.size
                ops += ContentProviderOperation.newInsert(ContactsContract.Groups.CONTENT_URI)
                    .withValue(ContactsContract.Groups.TITLE, normalized)
                    .withValue(ContactsContract.Groups.ACCOUNT_NAME, null)
                    .withValue(ContactsContract.Groups.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.Groups.GROUP_VISIBLE, 1)
                    .withValue(ContactsContract.Groups.SHOULD_SYNC, 0)
                    .build()
                GroupRef(backReference = index)
            }
        }

        val rawIndex = ops.size
        ops += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
            .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
            .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null).build()
        fun add(mime: String, values: Map<String, Any?>) {
            val builder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                .withValue(ContactsContract.Data.MIMETYPE, mime)
            values.forEach { (key, value) -> builder.withValue(key, value) }
            ops += builder.build()
        }
        if (card.formattedName.isNotBlank() || card.given.isNotBlank() || card.family.isNotBlank() ||
            card.phoneticFamily.isNotBlank() || card.phoneticGiven.isNotBlank() || card.phoneticMiddle.isNotBlank()) {
            add(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE, mapOf(
                ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME to card.formattedName,
                ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME to card.given,
                ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME to card.family,
                ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME to card.middle,
                ContactsContract.CommonDataKinds.StructuredName.PHONETIC_FAMILY_NAME to card.phoneticFamily,
                ContactsContract.CommonDataKinds.StructuredName.PHONETIC_GIVEN_NAME to card.phoneticGiven,
                ContactsContract.CommonDataKinds.StructuredName.PHONETIC_MIDDLE_NAME to card.phoneticMiddle
            ))
        }
        card.phones.distinct().forEach { (phone, type) ->
            add(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, mapOf(
                ContactsContract.CommonDataKinds.Phone.NUMBER to phone,
                ContactsContract.CommonDataKinds.Phone.TYPE to type
            ))
        }
        card.emails.distinct().forEach { (email, type) ->
            add(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE, mapOf(
                ContactsContract.CommonDataKinds.Email.ADDRESS to email,
                ContactsContract.CommonDataKinds.Email.TYPE to type
            ))
        }
        if (card.organization.isNotBlank() || card.title.isNotBlank()) add(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
            mapOf(ContactsContract.CommonDataKinds.Organization.COMPANY to card.organization,
                ContactsContract.CommonDataKinds.Organization.TITLE to card.title))
        if (card.nickname.isNotBlank()) add(ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
            mapOf(ContactsContract.CommonDataKinds.Nickname.NAME to card.nickname))
        if (card.website.isNotBlank()) add(ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE,
            mapOf(ContactsContract.CommonDataKinds.Website.URL to card.website))
        card.imAccounts.distinct().forEach { (protocolName, account) ->
            val protocol = imProtocolFromName(protocolName)
            add(ContactsContract.CommonDataKinds.Im.CONTENT_ITEM_TYPE, mapOf(
                ContactsContract.CommonDataKinds.Im.DATA to account,
                ContactsContract.CommonDataKinds.Im.PROTOCOL to protocol.first,
                ContactsContract.CommonDataKinds.Im.CUSTOM_PROTOCOL to protocol.second
            ))
        }
        if (card.note.isNotBlank()) add(ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE,
            mapOf(ContactsContract.CommonDataKinds.Note.NOTE to card.note))
        groupRefs.forEach { group ->
            val builder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE)
            if (group.id != null) {
                builder.withValue(ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID, group.id)
            } else {
                builder.withValueBackReference(
                    ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID,
                    group.backReference ?: error("联系人群组引用无效")
                )
            }
            ops += builder.build()
        }
        return ops
    }

    private fun imProtocolToName(protocol: Int): String = when (protocol) {
        ContactsContract.CommonDataKinds.Im.PROTOCOL_AIM -> "AIM"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_MSN -> "MSN"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_YAHOO -> "YAHOO"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_SKYPE -> "SKYPE"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_QQ -> "QQ"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_GOOGLE_TALK -> "GOOGLE_TALK"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_ICQ -> "ICQ"
        ContactsContract.CommonDataKinds.Im.PROTOCOL_JABBER -> "JABBER"
        else -> "CUSTOM"
    }

    private fun imProtocolFromName(name: String): Pair<Int, String?> = when (name.uppercase(Locale.ROOT)) {
        "AIM" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_AIM to null
        "MSN" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_MSN to null
        "YAHOO" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_YAHOO to null
        "SKYPE" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_SKYPE to null
        "QQ" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_QQ to null
        "GOOGLE_TALK" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_GOOGLE_TALK to null
        "ICQ" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_ICQ to null
        "JABBER" -> ContactsContract.CommonDataKinds.Im.PROTOCOL_JABBER to null
        else -> ContactsContract.CommonDataKinds.Im.PROTOCOL_CUSTOM to name.ifBlank { "CUSTOM" }
    }

    private fun phoneTypeToVCard(type: Int): String = when (type) {
        ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "HOME"
        ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "WORK"
        ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "CELL"
        ContactsContract.CommonDataKinds.Phone.TYPE_FAX_HOME -> "FAX,HOME"
        ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK -> "FAX,WORK"
        ContactsContract.CommonDataKinds.Phone.TYPE_PAGER -> "PAGER"
        ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> "VOICE"
        else -> "OTHER"
    }

    private fun emailTypeToVCard(type: Int): String = when (type) {
        ContactsContract.CommonDataKinds.Email.TYPE_WORK -> "WORK"
        ContactsContract.CommonDataKinds.Email.TYPE_MOBILE -> "CELL"
        ContactsContract.CommonDataKinds.Email.TYPE_OTHER -> "OTHER"
        else -> "HOME"
    }

    private fun typeParameters(header: String): Set<String> =
        Regex("(?:^|;)TYPE=([^;:]+)", RegexOption.IGNORE_CASE)
            .find(header)?.groupValues?.getOrNull(1)
            ?.trim('"')?.split(',')?.map { it.trim().uppercase(Locale.ROOT) }?.toSet()
            ?: emptySet()

    private fun phoneTypeFromVCard(header: String): Int {
        val types = typeParameters(header)
        return when {
            // FAX must be checked before HOME/WORK; exported labels contain both.
            "FAX" in types && "WORK" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK
            "FAX" in types && "HOME" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_FAX_HOME
            "FAX" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
            "WORK" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_WORK
            "HOME" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_HOME
            "PAGER" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_PAGER
            "VOICE" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_MAIN
            "OTHER" in types -> ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
            else -> ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
        }
    }

    private fun emailTypeFromVCard(header: String): Int {
        val types = typeParameters(header)
        return when {
            "WORK" in types -> ContactsContract.CommonDataKinds.Email.TYPE_WORK
            "CELL" in types -> ContactsContract.CommonDataKinds.Email.TYPE_MOBILE
            "OTHER" in types -> ContactsContract.CommonDataKinds.Email.TYPE_OTHER
            else -> ContactsContract.CommonDataKinds.Email.TYPE_HOME
        }
    }

    private fun existingKeys(resolver: ContentResolver): MutableSet<String> {
        val keys = mutableSetOf<String>()
        val phoneCursor = resolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)
            ?: error("无法读取现有联系人电话，已停止导入以避免重复")
        phoneCursor.use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.let { number ->
                    val normalized = normalize(number)
                    if (normalized.isNotBlank()) keys += "p:$normalized"
                }
            }
        }
        val emailCursor = resolver.query(ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS), null, null, null)
            ?: error("无法读取现有联系人邮箱，已停止导入以避免重复")
        emailCursor.use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.let { email ->
                    val normalized = email.trim().lowercase(Locale.ROOT)
                    if (normalized.isNotBlank()) keys += "e:$normalized"
                }
            }
        }
        data class NameParts(var name: String = "", var organization: String = "", var title: String = "")
        val nameParts = mutableMapOf<Long, NameParts>()
        val dataCursor = resolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.CONTACT_ID, ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1, ContactsContract.Data.DATA4), null, null, null)
            ?: error("无法读取现有联系人姓名，已停止导入以避免重复")
        dataCursor.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val parts = nameParts.getOrPut(id) { NameParts() }
                when (cursor.getString(1)) {
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE ->
                        parts.name = cursor.getString(2).orEmpty()
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        parts.organization = cursor.getString(2).orEmpty()
                        parts.title = cursor.getString(3).orEmpty()
                    }
                }
            }
        }
        nameParts.values.forEach { parts ->
            val name = normalizeText(parts.name)
            if (name.isNotBlank()) {
                keys += "n:$name|o:${normalizeText(parts.organization)}|t:${normalizeText(parts.title)}"
            }
        }
        return keys
    }

    private fun normalize(value: String): String = value.filter { it.isDigit() }
    private fun normalizeText(value: String): String = value.trim()
        .lowercase(Locale.ROOT).filterNot { it.isWhitespace() }


    private fun escape(value: String): String = value.replace("\\", "\\\\")
        .replace("\r\n", "\n").replace("\r", "\n")
        .replace("\n", "\\n").replace(";", "\\;").replace(",", "\\,")

    private fun unescape(value: String): String {
        val out = StringBuilder()
        var escaped = false
        value.forEach { char ->
            if (escaped) {
                out.append(if (char == 'n' || char == 'N') '\n' else char)
                escaped = false
            } else if (char == '\\') escaped = true else out.append(char)
        }
        if (escaped) out.append('\\')
        return out.toString()
    }

    private fun splitEscaped(value: String, delimiter: Char): List<String> {
        val parts = mutableListOf<String>()
        var escaped = false
        var start = 0
        value.forEachIndexed { index, char ->
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == delimiter) {
                parts += value.substring(start, index)
                start = index + 1
            }
        }
        parts += value.substring(start)
        return parts
    }
}
