package de.markusfisch.android.binaryeye.database

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import de.markusfisch.android.zxingcpp.ZxingCpp.BarcodeFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ImportTest {
	@get:Rule
	val files = TemporaryFolder()

	private val context = RuntimeEnvironment.getApplication()
	private lateinit var db: Database

	private val textScans = listOf(
		Scan(
			text = "Line one\nLine \"two\", with; delimiters",
			raw = null,
			format = BarcodeFormat.QRCode,
			errorCorrectionLevel = "M",
			version = "4",
			sequenceSize = 2,
			sequenceIndex = 1,
			sequenceId = "abc",
			dateTime = "2026-01-02 03:04:05:006",
			label = "Shopping, list",
			pinned = true
		),
		Scan(
			text = "=HYPERLINK(\"http://example.com\")",
			raw = null,
			format = BarcodeFormat.EAN13,
			country = "DE",
			addOn = "12",
			price = "1.99",
			issueNumber = "7",
			dateTime = "2026-01-03 03:04:05:006"
		)
	)

	@Before
	fun setUp() {
		db = Database().apply { open(context) }
	}

	@Test
	fun roundTripsJson() {
		db.importScans(textScans)
		val json = db.getScansDetailed().use { it.exportJson() }!!
		db.removeScans()

		val result = import(json.toByteArray())

		assertEquals(2, result?.imported)
		assertEquals(0, result?.skipped)
		assertEquals(textScans.keys(), storedScans().keys())
	}

	@Test
	fun roundTripsCsvWithEitherDelimiter() {
		db.importScans(textScans)
		for (delimiter in listOf(",", ";")) {
			val csv = db.getScansDetailed().use { it.exportCsv(delimiter) }
			db.removeScans()

			val result = import(csv.toByteArray())

			assertEquals(2, result?.imported)
			assertEquals(textScans.keys(), storedScans().keys())
		}
	}

	@Test
	fun roundTripsDatabaseWithBinaryContent() {
		val binary = Scan(
			text = "",
			raw = byteArrayOf(0, -1, 16),
			format = BarcodeFormat.DataMatrix,
			dateTime = "2026-01-04 03:04:05:006"
		)
		db.importScans(textScans + binary)
		val snapshot = files.newFile("snapshot.db")
		copyDatabaseSnapshot(
			context.getDatabasePath(Database.FILE_NAME).path,
			snapshot
		)
		db.removeScans()

		val result = import(snapshot.readBytes())

		assertEquals(3, result?.imported)
		assertEquals((textScans + binary).keys(), storedScans().keys())
	}

	@Test
	fun skipsScansAlreadyInHistory() {
		db.importScans(textScans)
		val json = db.getScansDetailed().use { it.exportJson() }!!

		val result = import(json.toByteArray())

		assertEquals(0, result?.imported)
		assertEquals(2, result?.skipped)
		assertEquals(2, storedScans().size)
	}

	@Test
	fun skipsBinaryScanExportedAsHexText() {
		db.importScans(
			listOf(
				Scan(
					text = "",
					raw = byteArrayOf(0, -1),
					format = BarcodeFormat.Aztec,
					dateTime = "2026-01-05 03:04:05:006"
				)
			)
		)
		val csv = db.getScansDetailed().use { it.exportCsv(",") }

		val result = import(csv.toByteArray())

		assertEquals(0, result?.imported)
		assertEquals(1, result?.skipped)
		assertArrayEquals(byteArrayOf(0, -1), storedScans().single().raw)
	}

	@Test
	fun importsOldDatabaseSchema() {
		val old = files.newFile("old.db")
		SQLiteDatabase.openOrCreateDatabase(old, null).use {
			it.execSQL(
				"""CREATE TABLE scans (
					_id INTEGER PRIMARY KEY AUTOINCREMENT,
					_datetime DATETIME NOT NULL,
					content TEXT NOT NULL,
					format TEXT NOT NULL)"""
			)
			it.execSQL(
				"""INSERT INTO scans (_datetime, content, format)
					VALUES ('2020-01-01 00:00:00:000', 'old', 'QR_CODE')"""
			)
		}

		val result = import(old.readBytes())

		assertEquals(1, result?.imported)
		val scan = storedScans().single()
		assertEquals("old", scan.text)
		assertEquals(BarcodeFormat.QRCode, scan.format)
		assertEquals(-1, scan.sequenceSize)
	}

	@Test
	fun skipsInvalidRows() {
		val json = """[
			{"_datetime": "2026-01-01 00:00:00:000", "format": "QRCode", "content": "ok"},
			{"_datetime": "2026-01-01 00:00:00:000", "format": "Nope", "content": "bad"},
			{"_datetime": "2026-01-01 00:00:00:000", "format": "QRCode", "content": ""},
			{"format": "QRCode", "content": "no date"}
		]"""

		val result = import(json.toByteArray())

		assertEquals(1, result?.imported)
		assertEquals(3, result?.skipped)
	}

	@Test
	fun rejectsUnreadableFiles() {
		db.importScans(textScans)
		val brokenFiles = listOf(
			"",
			"just some text",
			"pinned,_datetime,format,content\n0,2026,QRCode,\"unterminated",
			"[{\"broken json\"",
			"SQLite format 3\u0000 but not really a database"
		)
		for (broken in brokenFiles) {
			assertNull(broken, import(broken.toByteArray()))
		}
		assertEquals(2, storedScans().size)
	}

	@Test
	fun previewWritesNothing() {
		db.importScans(textScans)
		val json = db.getScansDetailed().use { it.exportJson() }!!
		db.removeScans()

		val preview = preview(json.toByteArray())

		assertEquals(2, preview?.scans?.size)
		assertEquals(0, preview?.skipped)
		assertEquals(0, storedScans().size)
	}

	@Test
	fun previewCountsRepeatedRowsOnce() {
		val row = """{"_datetime": "2026-01-01 00:00:00:000",
			"format": "QRCode", "content": "twice"}"""

		val preview = preview("[$row, $row]".toByteArray())
		val result = import("[$row, $row]".toByteArray())

		assertEquals(1, preview?.scans?.size)
		assertEquals(1, preview?.skipped)
		assertEquals(1, result?.imported)
		assertEquals(1, result?.skipped)
	}

	@Test
	fun previewMatchesImport() {
		db.importScans(textScans.take(1))
		val csv = """pinned,_datetime,format,name,content
			|"1","2026-01-02 03:04:05:006","QRCode",,"Line one
			|Line ""two"", with; delimiters"
			|"0","2026-02-01 00:00:00:000","QRCode",,"new"
			|"0","2026-02-01 00:00:00:000","Nope",,"bad"
			|""".trimMargin()

		val preview = preview(csv.toByteArray())
		val result = import(csv.toByteArray())

		assertEquals(listOf("new"), preview?.scans?.map { it.text })
		assertEquals(2, preview?.skipped)
		assertEquals(preview?.scans?.size, result?.imported)
		assertEquals(preview?.skipped, result?.skipped)
	}

	private class Outcome(val imported: Int, val skipped: Int)

	private fun preview(bytes: ByteArray) = db.previewImport(
		bytes.inputStream(),
		files.root
	)

	// What the history screen does after the user confirms.
	private fun import(bytes: ByteArray): Outcome? = preview(bytes)?.let {
		val imported = db.importScans(it.scans)
		Outcome(imported, it.skipped + it.scans.size - imported)
	}

	private fun storedScans(): List<Scan> = db.getScansDetailed().use {
		val scans = mutableListOf<Scan>()
		while (it.moveToNext()) {
			db.getScan(it.getLong(Database.SCANS_ID))?.let { scan ->
				scans.add(scan)
			}
		}
		scans
	}

	// Everything an export keeps; ids and derived values differ.
	// Database.getScan() reads NULL columns as "".
	private fun List<Scan>.keys() = map {
		listOf(
			it.dateTime, it.text, it.raw?.toHexString(), it.format,
			it.label.orEmpty(), it.pinned, it.errorCorrectionLevel.orEmpty(),
			it.version.orEmpty(), it.sequenceSize, it.sequenceIndex,
			it.sequenceId, it.country.orEmpty(), it.addOn.orEmpty(),
			it.price.orEmpty(), it.issueNumber.orEmpty()
		)
	}.sortedBy { it[0] as String }
}
