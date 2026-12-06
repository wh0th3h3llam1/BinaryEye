package de.markusfisch.android.binaryeye.database

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import de.markusfisch.android.binaryeye.zxingcpp.migrateBarcodeFormatName
import de.markusfisch.android.zxingcpp.ZxingCpp.BarcodeFormat
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.io.InputStream

// Scans that are not in the history yet, and how many rows were left out
// because they are already there or cannot be read.
class ImportPreview(val scans: List<Scan>, val skipped: Int)

internal class ParsedScans(val scans: List<Scan>, val invalid: Int)

// Reads a file written by any of the history export options.
// Writes nothing; pass the scans to importScans() to save them.
fun Database.previewImport(
	inputStream: InputStream,
	tempDir: File
): ImportPreview? = try {
	readScans(inputStream.readBytes(), tempDir)?.let {
		val newScans = filterNewScans(it.scans)
		ImportPreview(newScans, it.invalid + it.scans.size - newScans.size)
	}
} catch (_: IOException) {
	null
} catch (_: JSONException) {
	null
} catch (_: SQLiteException) {
	null
}

internal fun readScans(bytes: ByteArray, tempDir: File): ParsedScans? {
	if (bytes.size >= SQLITE_HEADER.size &&
		bytes.copyOf(SQLITE_HEADER.size).contentEquals(SQLITE_HEADER)
	) {
		return readDatabase(bytes, tempDir)
	}
	val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
	return if (text.trimStart().startsWith("[")) {
		readJson(text)
	} else {
		readCsv(text)
	}
}

private fun readJson(text: String): ParsedScans {
	val array = JSONArray(text)
	val rows = (0 until array.length()).map { i ->
		val obj = array.optJSONObject(i)
		val get: (String) -> String? = { key ->
			if (obj == null || obj.isNull(key)) null else obj.optString(key)
		}
		get
	}
	return rows.toParsedScans()
}

private fun readCsv(text: String): ParsedScans? {
	val delimiter = text.firstOrNull { it == ',' || it == ';' || it == '\n' }
	if (delimiter == null || delimiter == '\n') {
		return null
	}
	val records = parseCsv(text, delimiter) ?: return null
	val header = records.firstOrNull() ?: return null
	if (Database.SCANS_TEXT !in header || Database.SCANS_FORMAT !in header) {
		return null
	}
	val columns = header.withIndex().associate { it.value to it.index }
	val rows = records.drop(1).filterNot {
		it.size == 1 && it[0].isEmpty()
	}.map { record ->
		val get: (String) -> String? = { key ->
			columns[key]?.let { record.getOrNull(it) }?.removeFormulaGuard()
		}
		get
	}
	return rows.toParsedScans()
}

// RFC 4180: quoted fields may contain delimiters, "" and line breaks.
internal fun parseCsv(text: String, delimiter: Char): List<List<String>>? {
	val records = mutableListOf<List<String>>()
	var record = mutableListOf<String>()
	val field = StringBuilder()
	var quoted = false
	var i = 0
	while (i < text.length) {
		val c = text[i]
		if (quoted) {
			if (c != '"') {
				field.append(c)
			} else if (i + 1 < text.length && text[i + 1] == '"') {
				field.append('"')
				++i
			} else {
				quoted = false
			}
		} else when (c) {
			'"' -> quoted = true
			delimiter -> {
				record.add(field.toString())
				field.setLength(0)
			}

			'\r' -> Unit
			'\n' -> {
				record.add(field.toString())
				field.setLength(0)
				records.add(record)
				record = mutableListOf()
			}

			else -> field.append(c)
		}
		++i
	}
	if (quoted) {
		return null
	}
	if (field.isNotEmpty() || record.isNotEmpty()) {
		record.add(field.toString())
		records.add(record)
	}
	return records
}

// Undo the prefix CsvExport adds to stop spreadsheets running formulas.
private fun String.removeFormulaGuard(): String {
	val unguarded = removePrefix("'")
	return if (unguarded.length < length && unguarded.needsFormulaGuard()) {
		unguarded
	} else {
		this
	}
}

private fun List<(String) -> String?>.toParsedScans(): ParsedScans {
	val scans = mapNotNull { it.toScan() }
	return ParsedScans(scans, size - scans.size)
}

// CSV and JSON exports write binary content as hex into the text
// field, so it cannot be told apart from text and is imported as text.
private fun ((String) -> String?).toScan(): Scan? {
	val get = this
	val text = get(Database.SCANS_TEXT)
	val format = get(Database.SCANS_FORMAT)?.toBarcodeFormat()
	val dateTime = get(Database.SCANS_DATETIME).emptyToNull()
	if (text.isNullOrEmpty() || format == null || dateTime == null) {
		return null
	}
	return Scan(
		text = text,
		raw = null,
		format = format,
		errorCorrectionLevel = get(
			Database.SCANS_ERROR_CORRECTION_LEVEL
		).emptyToNull(),
		version = get(Database.SCANS_VERSION).emptyToNull(),
		sequenceSize = get(Database.SCANS_SEQUENCE_SIZE)?.toIntOrNull() ?: -1,
		sequenceIndex = get(Database.SCANS_SEQUENCE_INDEX)?.toIntOrNull() ?: -1,
		sequenceId = get(Database.SCANS_SEQUENCE_ID) ?: "",
		country = get(Database.SCANS_GTIN_COUNTRY).emptyToNull(),
		addOn = get(Database.SCANS_GTIN_ADD_ON).emptyToNull(),
		price = get(Database.SCANS_GTIN_PRICE).emptyToNull(),
		issueNumber = get(Database.SCANS_GTIN_ISSUE_NUMBER).emptyToNull(),
		dateTime = dateTime,
		label = get(Database.SCANS_NAME).emptyToNull(),
		pinned = get(Database.SCANS_PINNED) == "1"
	)
}

private fun readDatabase(bytes: ByteArray, tempDir: File): ParsedScans {
	val file = File.createTempFile("history-import-", ".db", tempDir)
	try {
		file.writeBytes(bytes)
		SQLiteDatabase.openDatabase(
			file.path,
			null,
			SQLiteDatabase.OPEN_READONLY
		).use { source ->
			source.rawQuery("SELECT * FROM ${Database.SCANS}", null).use {
				val scans = mutableListOf<Scan>()
				var invalid = 0
				while (it.moveToNext()) {
					val scan = it.toImportedScan()
					if (scan != null) {
						scans.add(scan)
					} else {
						++invalid
					}
				}
				return ParsedScans(scans, invalid)
			}
		}
	} finally {
		SQLiteDatabase.deleteDatabase(file)
	}
}

// Columns missing from older database versions fall back to defaults.
private fun Cursor.toImportedScan(): Scan? {
	val text = getString(Database.SCANS_TEXT)
	val raw = getBlob(Database.SCANS_RAW)
	val format = getString(Database.SCANS_FORMAT).toBarcodeFormat()
	val dateTime = getString(Database.SCANS_DATETIME).emptyToNull()
	if ((text.isEmpty() && raw == null) || format == null || dateTime == null) {
		return null
	}
	return Scan(
		text = text,
		raw = raw,
		format = format,
		errorCorrectionLevel = getStringOrNull(
			Database.SCANS_ERROR_CORRECTION_LEVEL
		),
		version = getStringOrNull(Database.SCANS_VERSION),
		dataMask = getIntOrDefault(Database.SCANS_DATA_MASK, -1),
		symbol = getBitMatrix(
			Database.SCANS_SYMBOL_WIDTH,
			Database.SCANS_SYMBOL_HEIGHT,
			Database.SCANS_SYMBOL_DATA
		),
		sequenceSize = getIntOrDefault(Database.SCANS_SEQUENCE_SIZE, -1),
		sequenceIndex = getIntOrDefault(Database.SCANS_SEQUENCE_INDEX, -1),
		sequenceId = getString(Database.SCANS_SEQUENCE_ID),
		country = getStringOrNull(Database.SCANS_GTIN_COUNTRY),
		addOn = getStringOrNull(Database.SCANS_GTIN_ADD_ON),
		price = getStringOrNull(Database.SCANS_GTIN_PRICE),
		issueNumber = getStringOrNull(Database.SCANS_GTIN_ISSUE_NUMBER),
		dateTime = dateTime,
		label = getStringOrNull(Database.SCANS_NAME),
		pinned = getIntOrDefault(Database.SCANS_PINNED, 0) != 0
	)
}

// Keeps NULL and "" apart so a database import restores rows exactly.
private fun Cursor.getStringOrNull(name: String): String? {
	val idx = getColumnIndex(name)
	return if (idx < 0 || isNull(idx)) null else getString(idx)
}

private fun Cursor.getIntOrDefault(name: String, default: Int): Int {
	val idx = getColumnIndex(name)
	return if (idx < 0 || isNull(idx)) default else getInt(idx)
}

private fun String.toBarcodeFormat(): BarcodeFormat? = try {
	BarcodeFormat.valueOf(migrateBarcodeFormatName())
} catch (_: IllegalArgumentException) {
	null
}

private fun String?.emptyToNull(): String? = if (isNullOrEmpty()) null else this

private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray()
