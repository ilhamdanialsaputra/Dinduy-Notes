package app.dinduy

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** "1 note", "5 notes". */
fun cnt(n: Int, one: String, many: String = one + "s"): String = "$n " + (if (n == 1) one else many)

class Snack(val msg: String, val undo: (() -> Unit)?, val id: Long = System.nanoTime())

class Morph(
    val l: Float, val t: Float, val r: Float, val b: Float, val rad: Float, val color: Color,
    val r4: FloatArray? = null,  // radius 4 sudut (kiri-atas, kanan-atas, kanan-bawah, kiri-bawah) dalam px
    val ghost: Ghost? = null,    // gaya teks kartu, supaya teks kartu bisa pudar-silang dengan isi catatan saat morph
    val up: Boolean = false,     // true = kartu "Tambah catatan" dari bawah layar (skala isi mengikuti tinggi, bukan lebar)
    val card: Boolean = false,   // true = asalnya kartu catatan / tombol Baru (wadah + isi mengecil ke dalamnya); false = kartu "Tambah catatan" atau posisi tengah
    val book: Boolean = false,   // true = asalnya buku PDF di beranda (animasi sampul 3D, lihat Book.kt)
    val fabg: FabGhost? = null   // tidak null = asalnya tombol Baru: wadah ikut menggambar ikon + / label supaya morph-nya utuh (tombol asli disembunyikan)
)

/** Tampilan isi tombol Baru yang digambar di dalam wadah morph: ikon + (dan label "New" bila tombol sedang melebar). */
class FabGhost(val label: Boolean, val fg: Color)

class Ghost(
    val kind: String, val c2: Boolean, val fg: Color,
    val padH: androidx.compose.ui.unit.Dp, val padV: androidx.compose.ui.unit.Dp,
    val insTL: androidx.compose.ui.unit.Dp, val insBL: androidx.compose.ui.unit.Dp
)

sealed class Sheet {
    class LblEdit(val name: String) : Sheet()    // ganti nama / hapus label
    class Arc(val id: String) : Sheet()
    class Trs(val id: String) : Sheet()
    object Bk : Sheet()
    object EmptyTrash : Sheet()
}

class Pending(
    val notes: List<Note>, val pr: Prefs?, val nImg: Int, val at: Long, val dir: File, val ids: List<String>,
    val lbl: List<String> = emptyList(), val aids: List<String> = emptyList(),
    val pids: List<String> = emptyList(),          // id berkas PDF dalam cadangan
    val lps: List<String> = emptyList(),           // nama thumbnail kartu tautan dalam cadangan
    val cfg: Map<String, Int> = emptyMap(),        // pengaturan kecil di luar Prefs (mode baca PDF, efek balik halaman)
    val one: Boolean = false                       // true = berkas bagikan satu catatan (bukan cadangan penuh)
)

/** Dialog nama label. old == null: label baru; forNote != null: langsung dipasang ke catatan itu. */
class LblDlg(val old: String?, val forNote: String?)

/** Berkas .dinduy (catatan yang dibagikan atau cadangan): dikenali dari tipe MIME atau akhiran nama. */
fun isDinduyUri(ctx: android.content.Context, u: Uri): Boolean {
    val t = try { ctx.contentResolver.getType(u) } catch (e: Exception) { null }
    if (t == "application/x-dinduy") return true
    var name = ""
    try {
        ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex("_display_name")
            if (i >= 0 && c.moveToFirst()) name = c.getString(i) ?: ""
        }
    } catch (e: Exception) { }
    if (name.isEmpty()) name = u.lastPathSegment?.substringAfterLast('/') ?: ""
    return name.endsWith(".dinduy", true)
}

object Imgs {
    // sampul harus sudah ada di cache saat catatan dibuka (kalau tidak, ia muncul belakangan = kedip), jadi cache dibuat lega
    private val cache = object : android.util.LruCache<String, ImageBitmap>(maxOf(96L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.width * value.height * 4
    }

    fun peek(id: String): ImageBitmap? = cache.get(id)

    // maksimal 2 dekode bersamaan: saat app baru dibuka, semua sampul meminta dekode sekaligus (lonjakan memori + GC = lag)
    private val gate = java.util.concurrent.Semaphore(2)

    fun load(dir: File, id: String): ImageBitmap? {
        cache.get(id)?.let { return it }
        val f = File(dir, "$id.jpg")
        if (!f.exists()) return null
        gate.acquire()
        try {
            cache.get(id)?.let { return it }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            var s = 1
            while (o.outWidth / (s * 2) >= 1200) s *= 2
            val bm = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
            // unggah tekstur GPU sekarang (di thread IO), bukan saat pertama kali tergambar: upload ~7 MB di RenderThread itulah
            // yang membuat ornamen membeku sekejap saat foto pertama kali masuk layar
            try { bm.prepareToDraw() } catch (e: Throwable) { }
            val ib = bm.asImageBitmap()
            cache.put(id, ib)
            return ib
        } finally { gate.release() }
    }
}

@Composable
fun rememberImg(vm: AppVM, id: String): ImageBitmap? {
    // state di-key ke id: saat foto diganti (id baru) nilai lama dibuang dan gambar baru dimuat.
    // (produceState lama menyimpan nilai gambar sebelumnya, jadi `value == null` tak pernah true => foto tak berganti sampai aplikasi dimuat ulang)
    val st = androidx.compose.runtime.remember(id) { mutableStateOf(Imgs.peek(id)) }
    androidx.compose.runtime.LaunchedEffect(id) {
        if (id.isNotEmpty() && st.value == null) st.value = withContext(Dispatchers.IO) { Imgs.load(vm.imgDir, id) }
    }
    return st.value
}

const val WEL = "Notes that stay **neat**, quick, and easy on your thumb.\n\n## Start here\n\n" +
    "- Tap **New** to create a note\n- Press and hold a note card to select, delete, or duplicate it\n" +
    "- Press, hold, and drag a card to put it anywhere you like\n" +
    "- Swipe the bar above the keyboard to format text\n\n### To-do list\n\n- [x] Open Dinduy\n" +
    "- [ ] Write your first note\n- [ ] Tap a checkbox\n\n1. Type some text\n2. Pick a style in the bar\n" +
    "3. Tap the down arrow for reading mode\n\n> A plain, tidy quote.\n\n> [!TIP]\n> Tap the quote icon to pick another style.\n\n" +
    "> [!IDEA]\n> One note can hold many kinds of boxes.\n\n```js\nconst hello = (name) => \"Hello \" + name;\n```\n\n" +
    "| Feature | Status |\n|---|---|\n| Table | Ready |\n| Code | Ready |\n\n---\n\nHappy writing."

@androidx.compose.runtime.Stable
class AppVM(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val file = File(ctx.filesDir, "dinduy.json")
    val imgDir = File(ctx.filesDir, "img")
    private val sp = ctx.getSharedPreferences("dinduy", 0)

    // ---------- kolom beranda (mode 2 kolom) ----------
    // Tiap kartu punya kolom tetap (0 = kiri, 1 = kanan), jadi menukar dua kartu tidak membuat kartu lain pindah kolom.
    // Urutan di dalam kolom mengikuti urutan umum (sorted). Kartu tanpa kolom (baru / baru diedit) masuk ke kolom yang paling pendek.
    val lanes = mutableStateMapOf<String, Int>().also { m ->
        try {
            for (line in sp.getString("lanes", null).orEmpty().split('\n')) {
                val t = line.lastIndexOf('\t')
                if (t <= 0) continue
                val v = line.substring(t + 1).toIntOrNull() ?: continue
                if (v == 0 || v == 1) m[line.substring(0, t)] = v
            }
        } catch (e: Exception) { }
    }

    private fun saveLanes() {
        val ids = docs.map { it.id }.toHashSet()
        val sb = StringBuilder()
        for ((k, v) in lanes.toMap()) if (k in ids) sb.append(k).append('\t').append(v).append('\n')
        sp.edit().putString("lanes", sb.toString()).apply()
    }

    /** Simpan kolom beberapa kartu sekaligus. */
    fun setLanes(m: Map<String, Int>) {
        var ch = false
        for ((k, v) in m) if (lanes[k] != v) { lanes[k] = v; ch = true }
        if (ch) saveLanes()
    }

    fun clearLanes(ids: Collection<String>? = null) {
        var ch = false
        if (ids == null) { if (lanes.isNotEmpty()) { lanes.clear(); ch = true } }
        else for (k in ids) if (lanes.remove(k) != null) ch = true
        if (ch) saveLanes()
    }

    var pr by mutableStateOf(Prefs())
    val docs = mutableStateListOf<Note>()
    val labels = mutableStateListOf<String>()
    var filter by mutableStateOf<String?>(null)   // null = semua catatan, selain itu = nama label yang menyaring beranda
    // opsi "Hide labeled notes": catatan yang punya label disembunyikan dari beranda "Notes" dan hanya tampil lewat label di menu samping.
    // Disimpan di SharedPreferences (bukan di Prefs) supaya tidak mengubah format Prefs.
    var hideLabeled by mutableStateOf(sp.getBoolean("hideLbl", false))
    fun updateHideLabeled(v: Boolean) {
        if (hideLabeled == v) return
        hideLabeled = v
        sp.edit().putBoolean("hideLbl", v).apply()
    }
    var lblDlg by mutableStateOf<LblDlg?>(null)
    var snack by mutableStateOf<Snack?>(null)
    var sheet by mutableStateOf<Sheet?>(null)
    var ed by mutableStateOf<Ed?>(null)
    val nav = Nav(this)
    var morph: Morph? = null
    val openP = Animatable(0f)                 // progres morph catatan (0 = kartu, 1 = layar penuh), dibagi ke semua daftar
    var openId: String? = null                 // catatan yang sedang dibuka/ditutup, supaya kartu lain memberi ruang
    val cardMorph = HashMap<String, Morph>()   // posisi kartu beranda terkini, untuk morph keluar
    var fabMorph: Morph? = null                // posisi tombol Baru, untuk morph catatan baru
    var pending by mutableStateOf<Pending?>(null)

    // pengingat
    var remDlg by mutableStateOf<String?>(null)   // id catatan yang sedang diatur pengingatnya (lembar bawah)
    var remFilter by mutableStateOf(false)        // true = beranda hanya menampilkan catatan berpengingat
    var permTick by mutableStateOf(0)             // dinaikkan saat status izin notifikasi mungkin berubah
    var importTick by mutableStateOf(0)           // dinaikkan dari menu samping: AppRoot membuka pemilih berkas impor
    var onShareNote: ((String) -> Unit)? = null   // diisi MainActivity: bagikan satu catatan sebagai berkas .dinduy
    var sharedId: String? = null                  // id catatan hasil impor berkas .dinduy terakhir
    private val scheduled = HashMap<String, Long>()   // id catatan -> waktu alarm yang sudah dipasang

    // penutupan catatan: kartu tujuan bisa sedang bergerak (daftar digulir otomatis), jadi morph mengikutinya
    var closing = false                        // true selama morph keluar mengikuti kartu yang bergerak
    var revealId: String? = null               // catatan yang kartunya harus terlihat setelah menutup
    var revealTick by mutableStateOf(0)        // dinaikkan tiap menutup supaya beranda menggulir ke kartu itu
    var topSlot: Morph? = null                 // perkiraan posisi kartu paling atas, dipakai saat kartu tujuan belum tampil
    var morphTick by mutableStateOf(0)         // dinaikkan tiap frame saat morph bergerak (hanya dibaca di lambda gambar)
    var ghostVer by mutableStateOf(0)          // berubah saat bayangan teks kartu baru tersedia

    // kartu "Tambah catatan" (muncul dari bawah, bisa ditarik ke atas jadi catatan baru)
    var addOn by mutableStateOf(false)         // kartu diminta tampil
    var pdfBusy by mutableStateOf<String?>(null)   // nama PDF yang sedang disalin/dibuka dari aplikasi lain (null = tidak ada); menyalakan layar muat
    val addF = Animatable(0f)                  // pecahan tinggi layar yang tertutup kartu (0 = tersembunyi, 1 = layar penuh)
    val addFade = Animatable(1f)               // 1 = normal, menuju 0 saat morph catatan sudah mengambil alih bentuk kartu
    var addHand by mutableStateOf(false)       // true selama kartu menyerahkan bentuknya ke morph catatan
    var lastBk by mutableStateOf(sp.getLong("bk", 0L))

    // state beranda (dihoist supaya BackHandler di root bisa mengaturnya)
    var searchOn by mutableStateOf(false)
    var query by mutableStateOf("")
    val sel = mutableStateListOf<String>()
    val seen = HashSet<String>()

    // ---------- layar muat awal ----------
    /** false selama layar muat awal tampil. Beranda sudah dikomposisi di baliknya, jadi saat layar muat memudar semua catatan sudah jadi (tanpa animasi masuk satu-satu). */
    var bootDone by mutableStateOf(false)
    private var bootStarted = false

    /**
     * Pemanasan sekali per proses (dipanggil AppRoot): sampul, tekstur 3D buku, dan halaman terakhir beberapa PDF teratas dimuat DI SINI,
     * di balik layar muat. Dulu ini terjadi malas (saat kartu pertama kali disentuh / dibuka), itulah jeda di ketukan pertama setelah app dibuka.
     * Batas waktu 3,5 detik supaya app tidak pernah tertahan; tampil minimal [MIN_MS] supaya layar muat tidak berkedip sekilas.
     */
    fun boot() {
        if (bootStarted) return
        bootStarted = true
        val list = docs.toList().filter { it.dt == 0L && !it.a }
        val wpx = ctx.resources.displayMetrics.widthPixels
        viewModelScope.launch {
            val t0 = System.currentTimeMillis()
            try {
                kotlinx.coroutines.withTimeoutOrNull(3500L) {
                    withContext(Dispatchers.IO) {
                        for (d in list) if (d.cv.isNotEmpty()) { try { Imgs.load(imgDir, d.cv); BookAspect.ensure(imgDir, d.cv) } catch (e: Throwable) { } }
                        val books = list.filter { it.pdf.isNotEmpty() }.take(5)
                        for (d in books) {
                            try { BookArt.prepare(this@AppVM, ctx, d, wpx) }
                            catch (e: CancellationException) { throw e } catch (e: Throwable) { }
                        }
                        if (books.isNotEmpty()) try { BookTex.inner() } catch (e: Throwable) { }
                    }
                }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { }
            // tanpa layar muat: tidak ada jeda minimum, pemanasan berjalan di latar dan selesai secepat mungkin
            bootDone = true
        }
    }

    // ---------- suara (rekam, putar, model, transkripsi) ----------
    val rec = Rec(ctx, viewModelScope)
    val player = Player(ctx, viewModelScope)
    val models = Models(ctx, viewModelScope,
        { m -> show(m); Bg.done(ctx, "Download stopped", "Open Dinduy and tap Resume.") },
        { k -> onModelReady(k) },
        { bgSync() })
    var audVer by mutableStateOf(0)                // dinaikkan saat berkas suara berubah (rekam / pulihkan)
    var trId by mutableStateOf<String?>(null)      // id suara yang sedang ditranskripsi
    var trStage by mutableStateOf(0)               // 0 menyiapkan suara, 1 memuat model, 2 menranskripsi, 3 membatalkan
    var needModel by mutableStateOf(false)         // dialog "belum ada model / API key"
    var trInfo by mutableStateOf("")               // keterangan tambahan tahap (mis. "Bagian 2 dari 5")
    val vault = KeyVault(ctx)
    var gqSet by mutableStateOf(vault.has())       // ada API key Groq tersimpan
    var gqHint by mutableStateOf("")               // key yang disamarkan untuk ditampilkan (gsk_••••1a2b)
    var gqState by mutableStateOf(0)               // 0 diam, 1 menguji, 2 berhasil, 3 gagal
    var gqMsg by mutableStateOf("")
    private var trJob: Job? = null

    private var saveJob: Job? = null
    private val now get() = System.currentTimeMillis()

    init {
        Rem.hook = this
        Bg.onStopRec = { stopRec() }
        load()
        syncReminders()
        player.onError = { m -> show(m) }
        gcAudio()
        if (gqSet) viewModelScope.launch {
            val k = withContext(Dispatchers.IO) { vault.load() }
            if (k == null) gqSet = false else gqHint = KeyVault.mask(k)
        }
    }

    override fun onCleared() {
        if (Rem.hook === this) Rem.hook = null
        Bg.onStopRec = null
        Bg.stop(ctx)
        rec.cancel()
        player.stop()
        super.onCleared()
    }

    /** Samakan alarm sistem dengan data catatan (dipasang, diganti, atau dibatalkan seperlunya). */
    fun syncReminders() {
        try { Rem.sync(ctx, docs.toList(), scheduled) } catch (e: Exception) { }
    }

    private fun load() {
        var db: Db? = null
        try {
            if (file.exists()) db = J.decodeFromString(Db.serializer(), file.readText())
        } catch (e: Exception) {
        }
        if (db == null) {
            val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            pr = Prefs()   // mode otomatis + warna Material You mengikuti perangkat
            val t = now
            docs.add(Note(id = "w", t = "Welcome to Dinduy", bl = md(WEL), x = "", u = t, c = t))
            docs[0] = docs[0].copy(x = plainOf(docs[0].bl))
            save()
        } else {
            pr = db.pr
            docs.addAll(db.docs.filter { it.dt == 0L || now - it.dt < 2592000000L })
            labels.addAll(db.lbl)
            syncLabels()
            // muat semua sampul ke cache di latar belakang agar kartu bersampul tak muncul belakangan (kedip) saat masuk layar
            val covers = docs.filter { it.cv.isNotEmpty() }.map { it.cv }
            if (covers.isNotEmpty()) viewModelScope.launch(Dispatchers.IO) {
                covers.forEach { try { Imgs.load(imgDir, it) } catch (e: Throwable) { } }
            }
        }
    }

    fun save() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(200)
            // pekerjaan simpan (alarm, encode JSON) jangan jatuh di tengah animasi buka/tutup catatan: tunggu sampai tenang (maks ~2 dtk)
            var guard = 0
            while ((openP.isRunning || FabFx.drag) && guard++ < 40) delay(50)
            syncReminders()
            val db = Db(pr, docs.toList(), labels.toList())
            withContext(Dispatchers.IO) { write(db) }
        }
    }

    fun saveNow() {
        saveJob?.cancel()
        syncReminders()
        write(Db(pr, docs.toList(), labels.toList()))
    }

    // Catatan itu immutable: JSON catatan yang tidak berubah dipakai ulang, jadi menyimpan setelah mengetik hanya
    // meng-encode catatan yang diedit (bukan seluruh database). Hasil berkasnya identik dengan encode biasa.
    private val noteJson = java.util.IdentityHashMap<Note, String>()

    private fun encodeDb(db: Db): String = synchronized(noteJson) {
        val keep = java.util.IdentityHashMap<Note, String>()
        val sb = StringBuilder(64 * 1024)
        sb.append("{\"pr\":").append(J.encodeToString(Prefs.serializer(), db.pr)).append(",\"docs\":[")
        for ((i, n) in db.docs.withIndex()) {
            if (i > 0) sb.append(',')
            val js = noteJson[n] ?: J.encodeToString(Note.serializer(), n)
            keep[n] = js
            sb.append(js)
        }
        sb.append("],\"lbl\":").append(J.encodeToString(ListSerializer(String.serializer()), db.lbl)).append('}')
        noteJson.clear(); noteJson.putAll(keep)
        sb.toString()
    }

    private fun write(db: Db) {
        try {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(encodeDb(db))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText()); tmp.delete()
            }
            WidgetUtil.refresh(ctx)   // widget homescreen ikut diperbarui saat catatan berubah
        } catch (e: Exception) {
        }
    }

    @JvmName("applyPr")
    fun setPr(p: Prefs) {
        pr = p; save()
    }

    // ---------- catatan ----------
    fun note(id: String): Note? = docs.firstOrNull { it.id == id }

    /** Ukuran huruf efektif sebuah catatan: milik catatan itu, atau bawaan bila belum diatur. */
    fun noteFs(id: String): Int = (note(id)?.fs?.takeIf { it > 0 } ?: pr.fs).coerceIn(14, 30)

    fun upd(id: String, f: (Note) -> Note) {
        val i = docs.indexOfFirst { it.id == id }
        if (i >= 0) {
            val old = docs[i]
            val nn = f(old)
            // catatan yang isinya baru diedit kembali ke atas (seperti Keep); posisi manualnya dilepas
            docs[i] = if (nn.u != old.u && nn.o == old.o && nn.o != 0L) nn.copy(o = 0L) else nn
            // catatan yang baru diedit naik ke atas: kolomnya dilepas supaya ia masuk ke kolom yang paling pendek
            // di-pin / dilepas pin: kartu pindah blok, jadi kolomnya dihitung ulang (slot kosong paling awal, mulai dari kiri)
            if (nn.u != old.u || nn.p != old.p) clearLanes(listOf(id))
            save()
        }
    }

    fun newNote(): Note {
        val t = now
        // dibuat saat melihat sebuah label -> otomatis berlabel itu (seperti Keep), supaya tidak hilang dari tampilan
        val n = Note(id = uid(), u = t, c = t, lb = listOfNotNull(filter))
        docs.add(0, n); save()
        return n
    }

    fun saveNote(id: String, title: String, bl: List<Blk>) {
        upd(id) { it.copy(t = title, bl = bl, x = plainOf(bl), u = now) }
    }

    /** Simpan blok tanpa mengubah teks / waktu ubah catatan (dipakai saat coretan lama diam-diam diberi jangkar huruf). */
    fun syncInk(id: String, bl: List<Blk>) {
        upd(id) { it.copy(bl = bl) }
    }

    fun dropIfEmpty(id: String, title: String, bl: List<Blk>) {
        if (title.isBlank() && plainOf(bl).isEmpty() && bl.none { it.isObj && it.ty != "hr" } && bl.none { it.ik.isNotEmpty() }) {
            // catatan kosong yang diberi pengingat tetap disimpan (seperti Google Keep)
            if (docs.removeAll { it.id == id && it.rm == 0L && it.au.isEmpty() && it.cv.isEmpty() }) save()
        }
    }

    // ---------- sampul catatan ----------
    fun setCover(id: String, img: String) {
        // cp lama dibiarkan sampai warna foto baru selesai dibaca, supaya palet berpindah mulus (tanpa kedip ke warna aplikasi)
        upd(id) { it.copy(cv = img, cx = .5f, cy = .5f, cz = 1f) }
        ensureCoverPal(id, force = true)
    }

    private val palBusy = HashSet<String>()

    /** Baca warna dominan sampul lalu simpan di catatan (cp). Tanpa force: hanya bila cp masih kosong (catatan lama / hasil pulihkan cadangan). */
    fun ensureCoverPal(id: String, force: Boolean = false) {
        val n = note(id) ?: return
        if (n.cv.isEmpty() || (!force && n.cp.isNotEmpty()) || !palBusy.add(id)) return
        val img = n.cv
        viewModelScope.launch {
            val seed = withContext(Dispatchers.IO) {
                try { Imgs.load(imgDir, img)?.asAndroidBitmap()?.let { coverSeed(it) } } catch (e: Throwable) { null }
            }
            palBusy.remove(id)
            if (seed != null) upd(id) { if (it.cv == img && it.cp != seed) it.copy(cp = seed) else it }
        }
    }

    /** Muat sampul ke cache lebih dulu (dipanggil saat catatan mulai dibuka). */
    fun prefetchImg(id: String) {
        if (id.isEmpty() || Imgs.peek(id) != null) return
        viewModelScope.launch(Dispatchers.IO) { try { Imgs.load(imgDir, id) } catch (e: Throwable) { } }
    }

    fun setTitleStyle(id: String, bold: Boolean, italic: Boolean, color: Int, align: String = "") {
        val n = note(id) ?: return
        if (n.tbo == bold && n.tit == italic && n.tcl == color && n.tal == align) return
        upd(id) { it.copy(tbo = bold, tit = italic, tcl = color, tal = align) }
    }

    /** Tambah gambar di akhir catatan langsung ke data (dipakai bila editornya sudah tidak ada, mis. aplikasi sempat dimatikan sistem selama galeri terbuka). */
    fun appendImages(id: String, imgs: List<Img>) {
        if (imgs.isEmpty()) return
        upd(id) { n ->
            val add = imgs.map { Blk(ty = "img", im = listOf(it)) }
            val tail = if (n.bl.lastOrNull()?.isText == true) emptyList() else listOf(Blk())
            val nb = n.bl + add + tail
            n.copy(bl = nb, x = plainOf(nb), u = System.currentTimeMillis())
        }
    }

    /** Ganti isi bingkai gambar langsung di data (padanan [appendImages] untuk "ganti foto"). */
    fun replaceImgData(id: String, bid: String, ix: Int, img: Img): Boolean {
        val n = note(id) ?: return false
        val b = n.bl.firstOrNull { it.id == bid } ?: return false
        if (ix !in b.im.indices) return false
        upd(id) { nn ->
            val nb = nn.bl.map { k ->
                if (k.id != bid) k
                else k.copy(im = k.im.mapIndexed { j, m -> if (j == ix) m.copy(id = img.id, o = img.o, px = .5f, py = .5f, z = 1f) else m })
            }
            nn.copy(bl = nb, x = plainOf(nb), u = System.currentTimeMillis())
        }
        return true
    }

    fun setCoverCrop(id: String, cv: String, x: Float, y: Float, z: Float) {
        val n = note(id) ?: return
        if (n.cv != cv || (n.cx == x && n.cy == y && n.cz == z)) return
        upd(id) { if (it.cv == cv) it.copy(cx = x, cy = y, cz = z) else it }
    }

    /** Gaya sampul per catatan: "" = gradasi, "f" = frame. */
    fun setCoverMode(id: String, m: String) {
        val n = note(id) ?: return
        if (n.cm == m) return
        upd(id) { it.copy(cm = m) }
    }

    /** Tema catatan (hue + backdrop). Tidak mengubah waktu ubah (u), jadi urutan kartu tidak bergeser. */
    fun setNoteTheme(id: String, th: Float, orn: String, ti: Float = 1f) {
        val n = note(id) ?: return
        if (n.th == th && n.orn == orn && n.ti == ti) return
        upd(id) { it.copy(th = th, orn = orn, ti = ti) }
    }

    fun removeCover(id: String) {
        val n = note(id) ?: return
        if (n.cv.isEmpty()) return
        upd(id) { it.copy(cv = "", cx = .5f, cy = .5f, cz = 1f, cp = "") }
        show("Cover removed") { upd(id) { it.copy(cv = n.cv, cx = n.cx, cy = n.cy, cz = n.cz, cp = n.cp) } }
    }

    fun live() = docs.filter { !it.a && it.dt == 0L }
    /** Catatan beranda setelah disaring label aktif. */
    fun liveF(all: Boolean = false): List<Note> {
        // all = true (pencarian): abaikan opsi sembunyikan, supaya catatan berlabel tetap bisa dicari dari beranda
        val hide = hideLabeled && !all && filter == null && !remFilter
        return live().filter { (filter == null || filter in it.lb) && (!remFilter || it.rm > 0L) && !(hide && it.lb.isNotEmpty()) }
    }

    // ---------- label ----------
    fun sortedLabels() = labels.sortedBy { it.lowercase() }
    fun labelCount(n: String) = live().count { n in it.lb }

    /** Pastikan setiap label yang dipakai catatan terdaftar di daftar label. */
    private fun syncLabels() {
        docs.forEach { d -> d.lb.forEach { n -> if (labels.none { it.equals(n, true) }) labels.add(n) } }
    }

    fun addLabel(raw: String, forNote: String? = null): Boolean {
        val n = raw.trim().take(30)
        if (n.isEmpty()) return false
        val ex = labels.firstOrNull { it.equals(n, true) }
        if (ex != null && forNote == null) { show("Label already exists"); return false }
        val name = ex ?: n.also { labels.add(it) }
        if (forNote != null) upd(forNote) { if (name in it.lb) it else it.copy(lb = it.lb + name) }
        save()
        return true
    }

    fun renameLabel(old: String, raw: String): Boolean {
        val n = raw.trim().take(30)
        if (n.isEmpty()) return false
        if (n == old) return true
        if (labels.any { !it.equals(old, true) && it.equals(n, true) }) { show("Label already exists"); return false }
        val ix = labels.indexOf(old)
        if (ix >= 0) labels[ix] = n
        for (i in docs.indices) {
            val d = docs[i]
            if (old in d.lb) docs[i] = d.copy(lb = d.lb.map { if (it == old) n else it }.distinct())
        }
        if (filter == old) filter = n
        save()
        return true
    }

    fun deleteLabel(name: String) {
        labels.remove(name)
        for (i in docs.indices) {
            val d = docs[i]
            if (name in d.lb) docs[i] = d.copy(lb = d.lb - name)
        }
        if (filter == name) filter = null
        save(); show("Label deleted")
    }

    fun toggleLabel(id: String, name: String) {
        upd(id) { it.copy(lb = if (name in it.lb) it.lb - name else it.lb + name) }
    }

    fun archived() = docs.filter { it.a && it.dt == 0L }.sortedByDescending { it.u }
    fun trashed() = docs.filter { it.dt != 0L }.sortedByDescending { it.dt }
    /** Kunci urut: posisi manual (hasil seret) bila ada, kalau tidak waktu ubah / waktu dibuat sesuai pilihan. */
    fun sortKey(n: Note) = if (n.o != 0L) n.o else if (pr.sort == "c") (if (n.c != 0L) n.c else n.u) else n.u
    fun sorted(l: List<Note>): List<Note> =
        if (remFilter) l.sortedBy { Rem.sortKey(it) }   // tampilan Pengingat: urut menurut waktu bunyi, yang terlewat di atas
        else l.sortedWith(compareByDescending<Note> { it.p }.thenByDescending { sortKey(it) }.thenBy { it.id })

    /** Ganti urutan bawaan (Diubah / Dibuat). Urutan manual hasil seret ikut dihapus supaya pilihan baru langsung terlihat. */
    fun setSort(s: String) {
        if (pr.sort == s) return
        for (i in docs.indices) if (docs[i].o != 0L) docs[i] = docs[i].copy(o = 0L)
        clearLanes()
        setPr(pr.copy(sort = s))
    }

    /**
     * Simpan urutan baru hasil seret. `ids` = urutan atas -> bawah untuk satu kelompok (disematkan atau tidak).
     * Kunci urut yang sudah dimiliki kelompok itu dibagikan ulang menurut urutan baru, jadi catatan lain
     * (yang tersembunyi oleh label / filter) tetap berada di tempatnya.
     */
    fun moveOrder(ids: List<String>, keepLanes: Boolean = false) {
        val live = ids.mapNotNull { note(it) }
        if (live.size < 2) return
        // 1 kolom: kolom lama tidak berlaku lagi untuk urutan baru (2 kolom menghitung ulang). 2 kolom menyimpan kolomnya sendiri.
        if (!keepLanes) clearLanes(ids)
        val keys = live.map { sortKey(it) }.sortedDescending().toMutableList()
        for (i in 1 until keys.size) if (keys[i] >= keys[i - 1]) keys[i] = keys[i - 1] - 1L
        val m = HashMap<String, Long>()
        live.forEachIndexed { i, n -> m[n.id] = keys[i] }
        var changed = false
        for (i in docs.indices) {
            val k = m[docs[i].id] ?: continue
            if (docs[i].o != k) { docs[i] = docs[i].copy(o = k); changed = true }
        }
        if (changed) save()
    }

    fun show(msg: String, undo: (() -> Unit)? = null) {
        snack = Snack(msg, undo)
    }

    fun mark(ids: List<String>, msg: String, f: (Note) -> Note) {
        val prev = ids.mapNotNull { note(it) }
        prev.forEach { p -> upd(p.id) { f(it) } }
        show(msg) { prev.forEach { p -> upd(p.id) { p } } }
    }

    // ---------- pengingat ----------
    fun setReminder(id: String, at: Long, rr: String) {
        val prev = note(id) ?: return
        upd(id) { it.copy(rm = at, rr = rr, rd = 0L) }
        show("Reminder set: " + Rem.fmt(at)) { upd(id) { it.copy(rm = prev.rm, rr = prev.rr, rd = prev.rd) } }
    }

    fun clearReminder(id: String) {
        val prev = note(id) ?: return
        upd(id) { it.copy(rm = 0L, rr = "", rd = 0L) }
        show("Reminder removed") { upd(id) { it.copy(rm = prev.rm, rr = prev.rr, rd = prev.rd) } }
    }

    /** Id salinan yang baru dibuat: kartunya langsung masuk (tanpa jeda berurutan) walau berada di bawah layar pertama. */
    val fastIn = HashSet<String>()

    /**
     * 1 kolom: salinan diletakkan TEPAT di bawah aslinya (kunci urut sedikit lebih kecil, kelompok sematan dan kolom yang sama).
     */
    private fun cloneAfter(d: Note, t: Long): Note {
        val c = d.copy(id = uid(), t = (d.t.ifEmpty { "Untitled" }) + " (copy)", u = t, c = t, o = sortKey(d) - 1L, a = false, rm = 0L, rr = "", rd = 0L)
        lanes[d.id]?.let { lanes[c.id] = it }
        fastIn.add(c.id)
        return c
    }

    /** 2 kolom: salinan bernomor urut [key] (di atas semua catatan sekelompok), tanpa kolom bawaan; kolomnya ditetapkan oleh pemanggil. */
    private fun cloneTop(d: Note, t: Long, key: Long): Note {
        val c = d.copy(id = uid(), t = (d.t.ifEmpty { "Untitled" }) + " (copy)", u = t, c = t, o = key, a = false, rm = 0L, rr = "", rd = 0L)
        fastIn.add(c.id)
        return c
    }

    fun duplicate(id: String) = duplicateAll(listOf(id))

    /**
     * Gandakan beberapa catatan sekaligus: satu kali simpan, satu pesan.
     *
     * 1 kolom: tiap salinan tepat di bawah aslinya.
     * 2 kolom: salinan selalu masuk di BARISAN TERATAS kelompoknya (disematkan / tidak), mengisi ruang kosong dari kiri secara selang-seling
     * (salinan ke-1 kiri, ke-2 kanan, dst). Catatan lain bergeser satu slot menurut urutan baca: bila jumlah salinan ganjil, semua catatan
     * sekelompok bertukar sisi kiri <-> kanan (aslinya yang tadi di kiri jadi di kanan); bila genap, sisinya tetap dan hanya turun.
     * Kolom ditetapkan langsung di sini (bukan dihitung ulang oleh tata letak), jadi hasilnya pasti dan tidak berkedip.
     */
    fun duplicateAll(ids: List<String>) {
        val src = ids.distinct().mapNotNull { note(it) }
        if (src.isEmpty()) return
        val t = now
        var first: String? = null
        if (pr.cols == 2) {
            val ordered = src.sortedWith(compareByDescending<Note> { it.p }.thenByDescending { sortKey(it) }.thenBy { it.id })
            val setL = HashMap<String, Int>()
            for (pinned in booleanArrayOf(true, false)) {
                val grp = ordered.filter { it.p == pinned }
                if (grp.isEmpty()) continue
                val peers = docs.filter { !it.a && it.dt == 0L && it.p == pinned && !(hideLabeled && it.lb.isNotEmpty()) }
                var top = t
                for (n in peers) top = maxOf(top, sortKey(n))
                val made = grp.mapIndexed { j, d -> cloneTop(d, t, top + (grp.size - j)) }
                val vis = made.filter { !(hideLabeled && it.lb.isNotEmpty()) }
                if (vis.size % 2 == 1) for (n in peers) lanes[n.id]?.let { setL[n.id] = 1 - it }
                vis.forEachIndexed { j, c -> setL[c.id] = j % 2 }
                for (c in made.asReversed()) docs.add(0, c)
                if (first == null) first = made.first().id
            }
            for ((k, v) in setL) lanes[k] = v
        } else {
            for (d in src) {
                val c = cloneAfter(d, t)
                docs.add(0, c)
                if (first == null) first = c.id
            }
        }
        save(); saveLanes()
        show(if (src.size == 1) "Note duplicated" else "${src.size} notes duplicated")
        revealId = first; revealTick++
    }

    fun purge(id: String) {
        docs.removeAll { it.id == id }; save(); gcAudio(); gcPdf(); show("Deleted forever")
    }

    fun purgeAll() {
        docs.removeAll { it.dt != 0L }; save(); gcAudio(); gcPdf(); show("Trash emptied")
    }

    // ---------- suara ----------
    fun audIds(): Set<String> {
        val s = LinkedHashSet<String>()
        docs.forEach { d -> d.au.forEach { s.add(it.id) } }
        return s
    }

    /** Hapus berkas suara yang tidak dipakai catatan mana pun (sisa rekaman batal, catatan terhapus, dll). */
    fun gcAudio() {
        if (rec.active) return
        val keep = audIds()
        viewModelScope.launch(Dispatchers.IO) {
            AudioFiles.dir(ctx).listFiles()?.forEach { f ->
                if (f.isFile && f.extension == "m4a" && f.nameWithoutExtension !in keep) f.delete()
            }
        }
    }

    // ---------- kerja latar belakang: notifikasi + layanan foreground ----------
    private var bgJob: Job? = null

    private fun bgSnap(): Bg.Snap? {
        val dl = models.list.firstOrNull { it.status == 1 }
        val tr = trId
        if (rec.active) return Bg.Snap("Recording audio", fmtTime(rec.ms), -2, true, true)
        if (dl != null) {
            val p = if (dl.total > 0L) (dl.got * 100L / dl.total).toInt().coerceIn(0, 100) else -1
            val txt = if (p >= 0) "$p% · " + (dl.got / 1048576L) + " of " + (dl.total / 1048576L) + " MB" else "Preparing download…"
            return Bg.Snap("Downloading model " + modelLabel(dl.info.key), txt, p, false, false)
        }
        if (tr != null) {
            val st = when (trStage) {
                0 -> "Preparing audio…"
                1 -> "Loading model…"
                2 -> "Turning speech into text…"
                4 -> "Sending to Groq…"
                5 -> "Formatting…"
                else -> "Canceling…"
            }
            return Bg.Snap("Transcription in progress", if (trInfo.isNotEmpty()) st + " " + trInfo else st, -1, false, false)
        }
        PdfConv.snap()?.let { return it }
        return null
    }

    /** Menyalakan notifikasi berjalan selama ada unduhan / rekaman / transkripsi; mati sendiri saat semuanya selesai. */
    fun bgSync() {
        if (bgJob?.isActive == true) return
        bgJob = viewModelScope.launch {
            while (true) {
                val sn = bgSnap() ?: break
                Bg.push(ctx, sn)
                kotlinx.coroutines.delay(1000)
            }
            bgJob = null
            Bg.stop(ctx)
        }
    }

    fun startRec(noteId: String, quiet: Boolean = false): Boolean {
        player.stop()
        val ok = rec.start(noteId)
        if (!ok) { if (!quiet) show("Can't start recording" + (rec.lastError?.let { " ($it)" } ?: "")) } else bgSync()
        return ok
    }

    /** Seperti [startRec], tapi perekam disiapkan di thread IO supaya animasi bilah rekam tidak tersendat. */
    suspend fun startRecAsync(noteId: String, quiet: Boolean = false): Boolean {
        player.stop()
        val ok = rec.startAsync(noteId)
        if (!ok) { if (!quiet) show("Can't start recording" + (rec.lastError?.let { " ($it)" } ?: "")) } else bgSync()
        return ok
    }

    fun stopRec() {
        val nid = rec.noteId ?: return
        if (nid == QuickFx.QID) { quickFinish(this); return }   // rekaman cepat belum punya catatan: dibuat saat selesai
        val a = rec.finish()
        if (a == null) {
            show("Recording was too short or failed")
            return
        }
        upd(nid) { it.copy(au = it.au + a, u = now) }
        audVer++
    }

    fun cancelRec() {
        rec.cancel()
    }

    fun removeAudio(noteId: String, audId: String) {
        val prev = note(noteId) ?: return
        val a = prev.au.firstOrNull { it.id == audId } ?: return
        if (trId == audId) cancelTranscribe()
        player.stopIf(audId)
        upd(noteId) { it.copy(au = it.au.filter { x -> x.id != audId }) }
        show("Audio deleted") {
            upd(noteId) { n -> if (n.au.any { it.id == audId }) n else n.copy(au = (n.au + a).sortedBy { it.at }) }
        }
    }

    private fun onModelReady(key: String) {
        val cur = models.list.firstOrNull { it.info.key == pr.wm }
        if (cur == null || cur.status != 2) setPr(pr.copy(wm = key))
        show("Transcription model is ready")
        Bg.done(ctx, "Transcription model ready", "You can now use it offline.")
    }

    fun cancelTranscribe() {
        if (trId != null) {
            trStage = 3
            trJob?.cancel()
            Groq.abort()
        }
    }

    // ---------- API key Groq (terenkripsi, tidak pernah masuk cadangan) ----------
    fun saveGroqKey(raw: String) {
        if (gqState == 1) return
        val k = KeyVault.clean(raw)
        if (k == null) {
            gqState = 3
            gqMsg = "Key format not recognized. Groq keys start with gsk_ and have no spaces. Try copying it again from Groq."
            return
        }
        gqState = 1
        gqMsg = "Contacting Groq…"
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) { Groq.test(k) }
            if (err != null) {
                gqState = 3
                gqMsg = err
            } else {
                val ok = withContext(Dispatchers.IO) { vault.save(k) }
                if (ok) {
                    gqSet = true
                    gqHint = KeyVault.mask(k)
                    gqState = 2
                    gqMsg = "Connected to Groq. The key is stored encrypted on this device."
                    if (pr.eng != "groq") setPr(pr.copy(eng = "groq"))
                } else {
                    gqState = 3
                    gqMsg = "The key is valid, but it couldn't be stored safely on this device."
                }
            }
        }
    }

    fun testSavedKey() {
        if (gqState == 1) return
        gqState = 1
        gqMsg = "Contacting Groq…"
        viewModelScope.launch {
            val k = withContext(Dispatchers.IO) { vault.load() }
            if (k == null) {
                gqSet = false; gqHint = ""
                gqState = 3
                gqMsg = "Key not found on this device. Enter it again."
            } else {
                val err = withContext(Dispatchers.IO) { Groq.test(k) }
                if (err == null) { gqState = 2; gqMsg = "Key works. Groq is ready." } else { gqState = 3; gqMsg = err }
            }
        }
    }

    fun removeGroqKey() {
        vault.clear()
        gqSet = false; gqHint = ""; gqState = 0; gqMsg = ""
        show("API key removed from this device")
    }

    /** "groq", "off", atau "" (belum ada mesin yang siap). Mengikuti pilihan pengguna, jatuh ke yang tersedia. */
    fun engineNow(): String {
        val g = gqSet
        val o = models.anyReady()
        return when {
            pr.eng == "off" && o -> "off"
            g -> "groq"
            o -> "off"
            else -> ""
        }
    }

    private suspend fun groqSegs(src: File, audId: String, key: String, temps: MutableList<File>): List<TSeg> {
        val parts = withContext(Dispatchers.IO) { Groq.prepare(ctx, src, audId, temps) { ensureActive() } }
        val segs = ArrayList<TSeg>()
        for ((i, p) in parts.withIndex()) {
            trStage = 4
            trInfo = if (parts.size > 1) "Part ${i + 1} of ${parts.size}" else ""
            val f = p.first
            val off = p.second
            val mime = if (f.extension == "m4a") "audio/mp4" else "audio/wav"
            val r = withContext(Dispatchers.IO) { Groq.transcribe(key, f, mime, pr.gl) }
            for (s in r) segs.add(TSeg(s.st + off, s.en + off, s.tx))
        }
        return segs
    }

    private suspend fun offlineSegs(src: File, mf: File, temps: MutableList<File>): List<TSeg> {
        val w = File(ctx.cacheDir, "tr_" + src.nameWithoutExtension + ".wav")
        temps.add(w)
        withContext(Dispatchers.IO) { WavDecoder.decode(src, w) { ensureActive() } }
        trStage = 1
        val model = withContext(Dispatchers.Default) { Whisper.loadModel(ctx, mf.absolutePath) }
        try {
            trStage = 2
            val lang = if (pr.gl.isEmpty()) "auto" else pr.gl
            val res = withContext(Dispatchers.Default) {
                Whisper.transcribe(model, w.absolutePath, WhisperConfig(language = lang))
            }
            val out = ArrayList<TSeg>()
            for (s in res.segments) out.add(TSeg(s.startMs / 1000.0, s.endMs / 1000.0, s.text.trim()))
            if (out.isEmpty() && res.text.isNotBlank()) out.add(TSeg(0.0, 0.0, res.text.trim()))
            return out
        } finally {
            withContext(NonCancellable) {
                try { Whisper.releaseModel(model) } catch (e: Throwable) { }
            }
        }
    }

    /** Suara -> teks. Groq (online, prioritas) atau Whisper offline; hasilnya jadi blok "Transkrip N" di isi catatan. */
    fun transcribe(noteId: String, audId: String) {
        if (trId != null) return
        val eng = engineNow()
        if (eng.isEmpty()) {
            needModel = true
            return
        }
        val src = AudioFiles.file(ctx, audId)
        if (!src.exists()) {
            show("Audio file not found")
            return
        }
        val mf = if (eng == "off") models.readyFile(pr.wm) else null
        if (eng == "off" && mf == null) {
            needModel = true
            return
        }
        trId = audId
        trStage = 0
        trInfo = ""
        bgSync()
        trJob = viewModelScope.launch {
            val temps = ArrayList<File>()
            try {
                var key: String? = null
                val segs: List<TSeg>
                if (eng == "groq") {
                    val k = withContext(Dispatchers.IO) { vault.load() }
                        ?: throw GroqException("API key not found. Enter it again in Voice transcription.")
                    key = k
                    segs = groqSegs(src, audId, k, temps)
                } else {
                    segs = offlineSegs(src, mf!!, temps)
                }
                val paras = Paras.build(segs)
                if (paras.isEmpty()) {
                    show("No speech detected")
                } else {
                    var chunks: List<Chunk>? = null
                    var fmtErr: String? = null
                    var fmtOk = 0
                    if (key != null && pr.gf) {
                        trStage = 5
                        trInfo = ""
                        val kk: String = key
                        val fr = withContext(Dispatchers.IO) { Groq.format(kk, paras) { ensureActive() } }
                        chunks = fr?.chunks?.ifEmpty { null }; fmtErr = fr?.err; fmtOk = fr?.ok ?: 0
                    }
                    applyTranscript(noteId, audId) { n -> Paras.blocks("Transcript $n", paras, chunks) }
                    // tanpa snackbar: pil di atas catatan (TranscriptPill) sudah memberi tahu transkrip selesai
                    Bg.done(ctx, "Transcript ready", "Your transcript is now in the note.")
                }
            } catch (e: CancellationException) {
                show("Transcription canceled")
                throw e
            } catch (e: Throwable) {
                if (trStage == 3) show("Transcription canceled")
                else {
                    val em = e.message ?: "unknown error"
                    show("Transcription failed: " + em)
                    Bg.done(ctx, "Transcription failed", em)
                }
            } finally {
                withContext(NonCancellable) { temps.forEach { try { it.delete() } catch (x: Exception) { } } }
                Groq.abort()
                trId = null
                trStage = 0
                trInfo = ""
            }
        }
    }

    private fun applyTranscript(noteId: String, audId: String, make: (Int) -> List<Blk>) {
        val n = note(noteId) ?: return
        val i = n.au.indexOfFirst { it.id == audId }
        if (i < 0) return
        val a = n.au[i]
        val blocks = make(i + 1)
        val ids = blocks.map { it.id }
        val e = ed
        val open = e != null && e.noteId == noteId && nav.stack.any { s -> s is Scr.Note && s.id == noteId }
        if (open && e != null) {
            e.putTranscript(a.tb, blocks)   // editor yang terbuka memegang isi catatan; ia yang menyimpannya
        } else {
            upd(noteId) { nn ->
                val nb = putBlocks(nn.bl, a.tb, blocks)
                nn.copy(bl = nb, x = plainOf(nb), u = now)
            }
        }
        upd(noteId) { nn -> nn.copy(au = nn.au.map { if (it.id == audId) it.copy(tb = ids) else it }) }
    }

    fun addMd(title: String, body: String): Note {
        val bl = md(body)
        val t = now
        val n = Note(id = uid(), t = title, bl = bl, x = plainOf(bl), u = t, c = t, lb = listOfNotNull(filter))
        docs.add(0, n); save()
        return n
    }

    suspend fun importMd(uris: List<Uri>): List<Note> = withContext(Dispatchers.IO) {
        val out = ArrayList<Note>()
        for (u in uris) {
            try {
                val text = ctx.contentResolver.openInputStream(u)?.bufferedReader()?.readText() ?: continue
                var name = "Note"
                ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex("_display_name")
                    if (c.moveToFirst() && i >= 0) name = c.getString(i)
                }
                out.add(withContext(Dispatchers.Main) { addMd(name.replace(Regex("\\.(md|markdown|txt)$", RegexOption.IGNORE_CASE), ""), text) })
            } catch (e: Exception) {
            }
        }
        out
    }

    // ---------- gambar ----------
    /** Sebab kegagalan impor terakhir (ditampilkan di snackbar supaya penyebabnya kelihatan). */
    var lastImgErr: String = ""

    /** Dekode gambar dari Uri galeri / kamera, sisi terpanjang <= 1600 px, sudah terputar sesuai EXIF. Dua jalur: ImageDecoder, lalu BitmapFactory. */
    private fun decodeUri(uri: Uri): Bitmap {
        var err: Throwable? = null
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { dec, info, _ ->
                    dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val mx = maxOf(info.size.width, info.size.height)
                    if (mx > 1600) {
                        val k = 1600f / mx
                        dec.setTargetSize(
                            (info.size.width * k).toInt().coerceAtLeast(1),
                            (info.size.height * k).toInt().coerceAtLeast(1)
                        )
                    }
                }
            } catch (e: Throwable) {
                err = e   // lanjut ke jalur BitmapFactory (mis. format yang ditolak ImageDecoder)
            }
        }
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            var s = 1
            while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 1600) s *= 2
            val raw = ctx.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s })
            } ?: throw IllegalStateException("image can't be read")
            // BitmapFactory tidak memutar gambar sesuai EXIF (foto kamera potret jadi miring), jadi diputar di sini
            val deg = try {
                ctx.contentResolver.openInputStream(uri)?.use { st ->
                    when (android.media.ExifInterface(st).getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )) {
                        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                } ?: 0f
            } catch (e: Throwable) { 0f }
            return if (deg != 0f) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, android.graphics.Matrix().apply { postRotate(deg) }, true) else raw
        } catch (e: Throwable) {
            throw if (err != null) IllegalStateException(err.javaClass.simpleName + ": " + (err.message ?: "") + " / " + e.javaClass.simpleName, e) else e
        }
    }

    suspend fun importImage(uri: Uri): Img? = withContext(Dispatchers.IO) {
        lastImgErr = ""
        try {
            val bm = decodeUri(uri)
            val out = Bitmap.createBitmap(bm.width, bm.height, Bitmap.Config.ARGB_8888)
            val cv = android.graphics.Canvas(out)
            cv.drawColor(android.graphics.Color.WHITE)
            cv.drawBitmap(bm, 0f, 0f, null)
            val id = uid()
            imgDir.mkdirs()
            val f = File(imgDir, "$id.jpg")
            FileOutputStream(f).use { if (!out.compress(Bitmap.CompressFormat.JPEG, 85, it)) throw IllegalStateException("couldn't save JPEG") }
            if (f.length() == 0L) throw IllegalStateException("image file is empty")
            val a = bm.width.toFloat() / bm.height
            Img(id = id, a = a, o = a)
        } catch (e: Throwable) {
            lastImgErr = e.javaClass.simpleName + (e.message?.let { ": " + it.take(80) } ?: "")
            null
        }
    }

    fun imgIds(): Set<String> {
        val s = LinkedHashSet<String>()
        docs.forEach { d -> d.bl.forEach { b -> b.im.forEach { s.add(it.id) } } }
        docs.forEach { d -> if (d.cv.isNotEmpty()) s.add(d.cv) }
        return s
    }

    // ---------- cadangan: ZIP (data.json + img/ + audio/ + pdf/ + lp/); format lama DINDUY01 tetap terbaca ----------
    fun backupName(): String {
        val c = java.util.Calendar.getInstance()
        fun p(n: Int) = n.toString().padStart(2, '0')
        return "dinduy-" + c.get(java.util.Calendar.YEAR) + p(c.get(java.util.Calendar.MONTH) + 1) +
            p(c.get(java.util.Calendar.DAY_OF_MONTH)) + "-" + p(c.get(java.util.Calendar.HOUR_OF_DAY)) +
            p(c.get(java.util.Calendar.MINUTE)) + ".dinduy"
    }

    private fun okFile(f: File) = f.exists() && f.length() > 0L

    /** Thumbnail kartu tautan yang sudah ada di cache perangkat untuk catatan-catatan ini (cacheDir/lp). */
    private fun linkThumbs(notes: List<Note>): List<File> {
        val out = LinkedHashMap<String, File>()
        for (n in notes) for (b in n.bl) if (b.ty == "lnk" && b.pi.isNotEmpty())
            for (f in LinkPreviews.cachedFiles(ctx, b.pi)) out[f.name] = f
        return out.values.toList()
    }

    /**
     * Tulis ZIP: data.json, img/ (foto + sampul), audio/ (suara), pdf/ (berkas PDF + coretannya), lp/ (thumbnail tautan).
     * full = true: cadangan penuh (ikut Prefs, daftar label, pengaturan baca PDF). full = false: bagikan satu catatan (kind = "note").
     * API key Groq tidak pernah ikut: ia tersimpan terenkripsi terpisah di KeyVault.
     */
    private fun writeZip(os: OutputStream, kind: String, notes: List<Note>, full: Boolean) {
        val imgs = LinkedHashSet<String>().also { st ->
            notes.forEach { d ->
                d.bl.forEach { b -> b.im.forEach { st.add(it.id) } }
                if (d.cv.isNotEmpty()) st.add(d.cv)
            }
        }.filter { id -> okFile(File(imgDir, "$id.jpg")) }
        val auds = notes.flatMap { d -> d.au.map { it.id } }.distinct().filter { id -> okFile(AudioFiles.file(ctx, id)) }
        val pdfs = notes.mapNotNull { it.pdf.takeIf { p -> p.isNotEmpty() } }.distinct().filter { id -> okFile(PdfFiles.file(ctx, id)) }
        val lps = linkThumbs(notes)
        val head = buildJsonObject {
            put("app", "dinduy")
            put("v", 4)
            put("at", now)
            if (kind.isNotEmpty()) put("kind", kind)
            if (full) {
                put("pr", J.encodeToJsonElement(pr))
                put("lbl", J.encodeToJsonElement(labels.toList()))
                put("sp", buildJsonObject {
                    put("pdfmode", sp.getInt("pdfmode", 0))
                    put("pdfcurl", sp.getInt("pdfcurl", 0))
                    put("hidelbl", if (hideLabeled) 1 else 0)
                })
            }
            put("docs", J.encodeToJsonElement(notes))
            put("img", JsonArray(imgs.map { JsonPrimitive(it) }))
            put("aud", JsonArray(auds.map { JsonPrimitive(it) }))
            put("pdf", JsonArray(pdfs.map { JsonPrimitive(it) }))
            put("lp", JsonArray(lps.map { JsonPrimitive(it.name.removeSuffix(".bin")) }))
        }
        val zos = ZipOutputStream(BufferedOutputStream(os, 65536))
        zos.setLevel(Deflater.DEFAULT_COMPRESSION)
        zos.putNextEntry(ZipEntry("data.json"))
        zos.write(head.toString().toByteArray(Charsets.UTF_8))
        zos.closeEntry()
        zos.setLevel(Deflater.NO_COMPRESSION)   // foto, suara, PDF sudah terkompresi
        for (id in imgs) {
            zos.putNextEntry(ZipEntry("img/$id.jpg"))
            File(imgDir, "$id.jpg").inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
        for (id in auds) {
            zos.putNextEntry(ZipEntry("audio/$id.m4a"))
            AudioFiles.file(ctx, id).inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
        for (id in pdfs) {
            zos.putNextEntry(ZipEntry("pdf/$id.pdf"))
            PdfFiles.file(ctx, id).inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
            val ink = PdfFiles.ink(ctx, id)
            if (okFile(ink)) {
                zos.putNextEntry(ZipEntry("pdf/$id.ink.json"))
                ink.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        for (f in lps) {
            zos.putNextEntry(ZipEntry("lp/" + f.name))
            f.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }
        zos.finish()
        zos.flush()
    }

    /** Cadangan penuh: semua catatan (termasuk arsip & sampah), foto, sampul, coretan, suara, PDF + coretan PDF, thumbnail tautan, pengaturan. */
    fun writeBackup(os: OutputStream) = writeZip(os, "", docs.toList(), true)

    /** Satu catatan jadi berkas .dinduy (ZIP yang sama dengan cadangan, tapi hanya berisi catatan ini dan aset yang dipakainya). */
    fun writeNoteFile(n: Note, os: OutputStream) {
        // label, sematan, arsip, sampah, pengingat, dan posisi seret itu milik pemilik; tidak ikut terkirim
        val clean = n.copy(lb = emptyList(), p = false, a = false, dt = 0L, rm = 0L, rr = "", rd = 0L, o = 0L)
        writeZip(os, "note", listOf(clean), false)
    }

    fun markBackedUp() {
        lastBk = now; sp.edit().putLong("bk", lastBk).apply()
    }

    private fun InputStream.readFully(b: ByteArray) {
        var o = 0
        while (o < b.size) {
            val r = read(b, o, b.size - o)
            if (r < 0) throw java.io.IOException("eof")
            o += r
        }
    }

    private fun JsonObject.num(k: String): Long = (this[k] as? JsonPrimitive)?.longOrNull ?: 0L
    private fun JsonObject.truthy(k: String): Boolean {
        val p = this[k] as? JsonPrimitive ?: return false
        return p.booleanOrNull ?: ((p.longOrNull ?: 0L) != 0L)
    }

    private fun docFrom(o: JsonObject): Note? {
        val id = (o["id"] as? JsonPrimitive)?.content ?: return null
        return if (o["bl"] != null) {
            try { J.decodeFromJsonElement<Note>(o) } catch (e: Exception) { null }
        } else {
            val h = (o["h"] as? JsonPrimitive)?.content
            val bl = if (h != null) htmlToBlocks(h) else md((o["b"] as? JsonPrimitive)?.content ?: "")
            val u = o.num("u").let { if (it == 0L) now else it }
            Note(
                id = id, t = (o["t"] as? JsonPrimitive)?.content ?: "", bl = bl, x = plainOf(bl), u = u,
                c = o.num("c").let { if (it == 0L) u else it }, a = o.truthy("a"), p = o.truthy("p"), dt = o.num("dt")
            )
        }
    }

    suspend fun stageBackup(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val dir = File(ctx.cacheDir, "bk")
            dir.deleteRecursively(); dir.mkdirs()
            val p: Pending? = ctx.contentResolver.openInputStream(uri)?.use { raw ->
                val ins = BufferedInputStream(raw, 65536)
                ins.mark(16)
                val h = ByteArray(8)
                var n = 0
                while (n < 8) {
                    val r = ins.read(h, n, 8 - n)
                    if (r < 0) break
                    n += r
                }
                ins.reset()
                if (n >= 8 && String(h, 0, 8) == "DINDUY01") stageLegacy(ins, dir)
                else if (n >= 4 && h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte()) stageZip(ins, dir)
                else null
            }
            if (p == null) false else {
                withContext(Dispatchers.Main) { pending = p }
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private val idRe = Regex("[\\w-]{1,40}")

    private fun prefsOf(m: JsonObject): Prefs? = try { m["pr"]?.let { J.decodeFromJsonElement<Prefs>(it) } } catch (e: Exception) { null }

    /** Cadangan lama: DINDUY01 + panjang header (LE) + header JSON + biner foto. */
    private fun stageLegacy(ins: InputStream, dir: File): Pending? {
        val h0 = ByteArray(12)
        ins.readFully(h0)
        if (String(h0, 0, 8) != "DINDUY01") return null
        val hl = ByteBuffer.wrap(h0, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (hl < 2 || hl > 64 * 1024 * 1024) return null
        val hb = ByteArray(hl)
        ins.readFully(hb)
        val m = J.parseToJsonElement(String(hb, Charsets.UTF_8)).jsonObject
        if ((m["app"] as? JsonPrimitive)?.content != "dinduy") return null
        val notes = m["docs"]!!.jsonArray.mapNotNull { (it as? JsonObject)?.let { o -> docFrom(o) } }
        val ids = ArrayList<String>()
        val buf = ByteArray(65536)
        for (e in (m["img"] as? JsonArray) ?: JsonArray(emptyList())) {
            val o = e as JsonObject
            val id = (o["id"] as JsonPrimitive).content
            var n = o.num("n")
            if (!idRe.matches(id) || n < 0) return null
            FileOutputStream(File(dir, "$id.jpg")).use { fo ->
                while (n > 0) {
                    val r = ins.read(buf, 0, minOf(buf.size.toLong(), n).toInt())
                    if (r < 0) throw java.io.IOException("eof")
                    fo.write(buf, 0, r); n -= r
                }
            }
            ids.add(id)
        }
        val lbl = (m["lbl"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
        return Pending(notes, prefsOf(m), ids.size, m.num("at").let { if (it == 0L) now else it }, dir, ids, lbl)
    }

    private val lpRe = Regex("[0-9a-f]{1,8}_\\d{1,6}")

    /** Cadangan baru / berkas bagikan: ZIP (data.json, img/, audio/, pdf/, lp/). Nama berkas dibentuk sendiri dari id yang divalidasi. */
    private fun stageZip(raw: InputStream, dir: File): Pending? {
        val zin = ZipInputStream(raw)
        var json: String? = null
        val imgs = ArrayList<String>()
        val auds = ArrayList<String>()
        val pdfs = ArrayList<String>()
        val lps = ArrayList<String>()
        val buf = ByteArray(65536)
        fun dump(f: File) {
            FileOutputStream(f).use { fo ->
                var r = zin.read(buf)
                while (r >= 0) { fo.write(buf, 0, r); r = zin.read(buf) }
            }
        }
        while (true) {
            val e = zin.nextEntry ?: break
            if (e.isDirectory) continue
            val name = e.name
            if (name == "data.json") {
                json = String(zin.readBytes(), Charsets.UTF_8)
            } else if (name.startsWith("img/") && name.endsWith(".jpg")) {
                val id = name.substring(4, name.length - 4)
                if (!idRe.matches(id)) continue
                dump(File(dir, "$id.jpg"))
                imgs.add(id)
            } else if (name.startsWith("audio/") && name.endsWith(".m4a")) {
                val id = name.substring(6, name.length - 4)
                if (!idRe.matches(id)) continue
                dump(File(dir, "$id.m4a"))
                auds.add(id)
            } else if (name.startsWith("pdf/") && name.endsWith(".ink.json")) {
                val id = name.substring(4, name.length - 9)
                if (!idRe.matches(id)) continue
                dump(File(dir, "$id.ink.json"))
            } else if (name.startsWith("pdf/") && name.endsWith(".pdf")) {
                val id = name.substring(4, name.length - 4)
                if (!idRe.matches(id)) continue
                dump(File(dir, "$id.pdf"))
                pdfs.add(id)
            } else if (name.startsWith("lp/") && name.endsWith(".bin")) {
                val nm = name.substring(3, name.length - 4)
                if (!lpRe.matches(nm)) continue
                dump(File(dir, "lp_$nm.bin"))
                lps.add(nm)
            }
        }
        val j = json ?: return null
        val m = J.parseToJsonElement(j).jsonObject
        if ((m["app"] as? JsonPrimitive)?.content != "dinduy") return null
        val arr = m["docs"] as? JsonArray ?: return null
        val notes = arr.mapNotNull { (it as? JsonObject)?.let { o -> docFrom(o) } }
        val lbl = (m["lbl"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
        val so = m["sp"] as? JsonObject
        val cfg = if (so == null) emptyMap<String, Int>() else listOf("pdfmode", "pdfcurl", "hidelbl").filter { so[it] != null }.associateWith { so.num(it).toInt() }
        val one = (m["kind"] as? JsonPrimitive)?.content == "note" && notes.size == 1
        return Pending(notes, prefsOf(m), imgs.size, m.num("at").let { if (it == 0L) now else it }, dir, imgs, lbl, auds, pdfs, lps, cfg, one)
    }

    /** Salin PDF (dan coretannya) dari folder staging. Untuk catatan yang tidak diambil dari cadangan, berkas yang sudah ada tidak ditimpa. */
    private fun copyPdfs(p: Pending, take: Set<String>) {
        if (p.pids.isEmpty()) return
        PdfFiles.dir(ctx)
        for (id in p.pids) {
            val src = File(p.dir, "$id.pdf")
            if (!src.exists()) continue
            val dst = PdfFiles.file(ctx, id)
            if (!dst.exists() || id in take) src.copyTo(dst, overwrite = true)
            val ink = File(p.dir, "$id.ink.json")
            val dink = PdfFiles.ink(ctx, id)
            if (ink.exists() && (!dink.exists() || id in take)) ink.copyTo(dink, overwrite = true)
        }
    }

    /** Pulihkan thumbnail kartu tautan ke cache supaya kartu tetap bergambar tanpa internet. */
    private fun copyThumbs(p: Pending) {
        if (p.lps.isEmpty()) return
        val d = File(ctx.cacheDir, "lp").also { it.mkdirs() }
        for (nm in p.lps) {
            val src = File(p.dir, "lp_$nm.bin")
            val dst = File(d, "$nm.bin")
            if (src.exists() && !dst.exists()) src.copyTo(dst)
        }
    }

    /**
     * Buka berkas .dinduy. Hasil: 0 = bukan berkas Dinduy yang sah; 1 = cadangan penuh (lembar pemulihan dibuka);
     * 2 = catatan yang dibagikan: langsung ditambahkan sebagai catatan baru (id-nya di [sharedId]).
     */
    suspend fun openDinduyFile(uri: Uri): Int {
        if (!stageBackup(uri)) return 0
        val p = pending ?: return 0
        if (!p.one) { sheet = Sheet.Bk; return 1 }
        pending = null
        val n = addShared(p) ?: return 0
        sharedId = n.id
        return 2
    }

    private suspend fun addShared(p: Pending): Note? {
        val src = p.notes.firstOrNull() ?: return null
        val t = now
        val hasPdf = src.pdf.isNotEmpty() && src.pdf in p.pids
        val npdf = if (hasPdf) uid() else ""   // id baru supaya PDF / coretan milik catatan lain di perangkat ini tidak tertimpa
        withContext(Dispatchers.IO) {
            imgDir.mkdirs()
            for (id in p.ids) {
                val d = File(imgDir, "$id.jpg")
                if (!d.exists()) File(p.dir, "$id.jpg").copyTo(d)
            }
            if (p.aids.isNotEmpty()) {
                AudioFiles.dir(ctx).mkdirs()
                for (id in p.aids) {
                    val d = AudioFiles.file(ctx, id)
                    if (!d.exists()) File(p.dir, "$id.m4a").copyTo(d)
                }
            }
            if (hasPdf) {
                File(p.dir, src.pdf + ".pdf").copyTo(PdfFiles.file(ctx, npdf), overwrite = true)
                val ink = File(p.dir, src.pdf + ".ink.json")
                if (ink.exists()) ink.copyTo(PdfFiles.ink(ctx, npdf), overwrite = true)
            }
            copyThumbs(p)
        }
        val n = src.copy(
            id = uid(), u = t, c = t, a = false, p = false, dt = 0L, lb = listOfNotNull(filter),
            rm = 0L, rr = "", rd = 0L, o = 0L, pdf = npdf
        )
        docs.add(0, n)
        save()
        withContext(Dispatchers.IO) { try { p.dir.deleteRecursively() } catch (e: Exception) { } }
        show("Note added: " + n.t.ifEmpty { "Untitled" })
        return n
    }

    fun applyBackup(replace: Boolean) {
        val p = pending ?: return
        pending = null
        // catatan yang benar-benar diambil dari cadangan: PDF + coretannya hanya ditimpa untuk catatan ini
        val take = HashSet<String>()
        if (replace) p.notes.forEach { take.add(it.id) }
        else for (d in p.notes) {
            val i = docs.indexOfFirst { it.id == d.id }
            if (i < 0 || d.u > docs[i].u) take.add(d.id)
        }
        val takePdf = p.notes.filter { it.id in take }.map { it.pdf }.filter { it.isNotEmpty() }.toSet()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                imgDir.mkdirs()
                p.ids.forEach { File(p.dir, "$it.jpg").copyTo(File(imgDir, "$it.jpg"), overwrite = true) }
                if (p.aids.isNotEmpty()) {
                    AudioFiles.dir(ctx).mkdirs()
                    p.aids.forEach { File(p.dir, "$it.m4a").copyTo(AudioFiles.file(ctx, it), overwrite = true) }
                }
                copyPdfs(p, takePdf)
                copyThumbs(p)
            }
            player.stop()
            audVer++
            if (replace) {
                docs.clear(); docs.addAll(p.notes)
                labels.clear(); labels.addAll(p.lbl)
                filter = null
                p.pr?.let { pr = it.copy(fs = it.fs.coerceIn(14, 30)) }
                p.cfg["pdfmode"]?.let { v -> sp.edit().putInt("pdfmode", v).apply(); PdfBus.mode = v }
                p.cfg["pdfcurl"]?.let { v -> sp.edit().putInt("pdfcurl", v).apply(); PdfBus.curl = v }
                p.cfg["hidelbl"]?.let { v -> updateHideLabeled(v == 1) }
            } else {
                for (d in p.notes) {
                    val i = docs.indexOfFirst { it.id == d.id }
                    if (i < 0) docs.add(d) else if (d.u > docs[i].u) docs[i] = d
                }
                p.lbl.forEach { n -> if (labels.none { it.equals(n, true) }) labels.add(n) }
            }
            syncLabels()
            save()
            if (replace) { gcAudio(); gcPdf() }
            val parts = arrayListOf(cnt(p.notes.size, "note"), cnt(p.nImg, "photo"), cnt(p.aids.size, "audio file"))
            if (p.pids.isNotEmpty()) parts.add(cnt(p.pids.size, "PDF"))
            show("Restored " + parts.dropLast(1).joinToString(", ") + ", and " + parts.last())
        }
    }
}
