package com.clarestelle.musictag

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.app.RecoverableSecurityException
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.images.ArtworkFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 音樂標籤（重寫版）：歌曲列表 → 多源搜尋標籤/歌詞/封面 → 寫回原檔案 */
class MainActivity : AppCompatActivity() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32; maxRequestsPerHost = 16
        }).build()
    private val fetchCache = java.util.concurrent.ConcurrentHashMap<String, Result>()

    private lateinit var status: TextView
    private lateinit var songList: LinearLayout
    private lateinit var titleIn: EditText
    private lateinit var artistIn: EditText
    private lateinit var albumIn: EditText
    private lateinit var yearIn: EditText
    private lateinit var genreIn: EditText
    private lateinit var trackIn: EditText
    private lateinit var lyricsIn: EditText
    private lateinit var coverView: ImageView
    private lateinit var candidateList: LinearLayout
    private var pageSongs: android.view.View? = null
    private var pageEdit: android.view.View? = null
    private var pageSettings: android.view.View? = null
    private var localSongs: List<Song> = emptyList()
    private var localAlbums: List<String> = emptyList()

    private var pickedFile: File? = null
    private var pickedName: String = ""
    private var pickedUri: Uri? = null
    private var coverBytes: ByteArray? = null
    private var pendingWriteUri: Uri? = null  // 等系統寫入授權的歌曲
    private var pendingBatchAfterConsent = false

    private val pink = Color.parseColor("#F48FB1")
    private val deepPink = Color.parseColor("#EC407A")
    private val purple = Color.parseColor("#BA68C8")
    private val ink = Color.parseColor("#5D4037")

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.WHITE); cornerRadius = 48f
            setStroke(3, Color.parseColor("#F8BBD0"))
        }
        setPadding(48, 40, 48, 40)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 36) }
    }

    private fun heading(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 19f; setTextColor(deepPink)
        typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, 20)
    }

    private fun field(hint: String): EditText = EditText(this).apply {
        this.hint = hint; textSize = 17f; setTextColor(ink)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#FFF5F8")); cornerRadius = 32f
            setStroke(2, Color.parseColor("#F8BBD0"))
        }
        setPadding(40, 36, 40, 36)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 20) }
    }

    private fun pillButton(text: String, color: Int): Button = Button(this).apply {
        this.text = text; textSize = 18f; setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD; isAllCaps = false
        background = GradientDrawable().apply { setColor(color); cornerRadius = 999f }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 8, 0, 8) }
        setPadding(0, 44, 0, 44)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(44, 56, 44, 56)
        }
        root.addView(TextView(this).apply {
            text = "🌸 音樂標籤 🎀"; textSize = 30f; setTextColor(deepPink)
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8)
        })
        root.addView(TextView(this).apply {
            text = "多源補標籤・歌詞・封面 ✨"; textSize = 14f
            setTextColor(purple); gravity = Gravity.CENTER; setPadding(0, 0, 0, 36)
        })
        status = TextView(this).apply {
            text = "選一首歌開始 🎵"; textSize = 15f; setTextColor(ink)
            gravity = Gravity.CENTER; setPadding(0, 0, 0, 28)
        }
        root.addView(status)

        val listCard = card()
        listCard.addView(heading("🎧 本機歌曲"))
        val scanBtn = pillButton("📂 掃描本機音樂", purple)
        songList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterIn = field("🔍 搜尋歌曲/歌手/專輯")
        val groupBtn = pillButton("💿 依專輯分組 / 🎤 依歌手分組", pink)
        val batchBtn = pillButton("✨ 批次匹配標籤", deepPink)
        val batchLyricsBtn = pillButton("🎤 批次匹配歌詞", purple)
        listCard.addView(scanBtn); listCard.addView(filterIn); listCard.addView(groupBtn); listCard.addView(batchBtn); listCard.addView(batchLyricsBtn); listCard.addView(songList)
        batchBtn.setOnClickListener { batchTag() }
        batchLyricsBtn.setOnClickListener { batchLyrics() }
        var groupByAlbum = false  // 第一次點先專輯分組，再點切歌手
        groupBtn.setOnClickListener {
            groupByAlbum = !groupByAlbum
            val groups = localSongs.groupBy { song ->
                if (groupByAlbum) song.album.ifEmpty { "未知專輯" }
                else song.artist.ifEmpty { "未知歌手" } }
            songList.removeAllViews()
            for ((g, songs) in groups.toSortedMap()) {
                songList.addView(TextView(this).apply {
                    text = (if (groupByAlbum) "💿 " else "🎤 ") + g + "（${songs.size} 首）"
                    textSize = 17f; setTextColor(deepPink); typeface = Typeface.DEFAULT_BOLD
                    setPadding(16, 28, 16, 12) })
                for (song in songs) songList.addView(TextView(this).apply {
                    text = "🎵 ${song.title} — ${song.artist}"; textSize = 15f
                    setTextColor(ink); setPadding(28, 28, 28, 28)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFF5F8")); cornerRadius = 28f }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 14) }
                    setOnClickListener {
                        pageEdit?.visibility = android.view.View.VISIBLE
                        pageSongs?.visibility = android.view.View.GONE
                        pageSettings?.visibility = android.view.View.GONE
                        loadSong(ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id),
                            song.fileName.ifEmpty { "${song.title}.mp3" })
                    } })
            }
            status.text = if (groupByAlbum) "依專輯分組 💿" else "依歌手分組 🎤"
        }
        filterIn.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                val q = e?.toString()?.trim()?.lowercase() ?: ""
                for (i in 0 until songList.childCount) {
                    val v = songList.getChildAt(i) as? TextView ?: continue
                    v.visibility = if (q.isEmpty() || v.text.toString().lowercase().contains(q))
                        android.view.View.VISIBLE else android.view.View.GONE
                }
            }
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
        })
        root.addView(listCard)
        pageSongs = listCard

        val editCard = card()
        editCard.addView(heading("💖 編輯標籤"))
        coverView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(420, 420).apply {
                gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 0, 0, 24)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FCE4EC")); cornerRadius = 48f
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        titleIn = field("歌名 🎵"); artistIn = field("歌手 🌷"); albumIn = field("專輯 💿")
        yearIn = field("年份"); genreIn = field("曲風"); trackIn = field("曲號")
        lyricsIn = field("歌詞 🎤").apply {
            minLines = 5; maxLines = 8; gravity = Gravity.TOP
            isVerticalScrollBarEnabled = true
            movementMethod = android.text.method.ScrollingMovementMethod()
        }
        val pickBtn = pillButton("🎵 從檔案選一首", pink)
        val searchBtn = pillButton("🔍 多源搜尋標籤/歌詞/封面", deepPink)
        val saveBtn = pillButton("💾 寫回原檔案", purple)
        editCard.addView(coverView)
        editCard.addView(titleIn); editCard.addView(artistIn); editCard.addView(albumIn)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(yearIn, genreIn, trackIn).forEach {
            it.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(6, 0, 6, 20) }
            row.addView(it)
        }
        editCard.addView(row)
        editCard.addView(pickBtn); editCard.addView(searchBtn)
        candidateList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        editCard.addView(candidateList)
        editCard.addView(lyricsIn); editCard.addView(saveBtn)
        root.addView(editCard)
        pageEdit = editCard; editCard.visibility = android.view.View.GONE
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tab(label: String, showEdit: Boolean): Button = Button(this).apply {
            text = label; textSize = 18f; isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(8, 0, 8, 0) }
            setPadding(0, 40, 0, 40)
            background = GradientDrawable().apply { setColor(if (showEdit) purple else deepPink); cornerRadius = 999f }
            setTextColor(Color.WHITE)
            setOnClickListener {
                listCard.visibility = if (showEdit) android.view.View.GONE else android.view.View.VISIBLE
                editCard.visibility = if (showEdit) android.view.View.VISIBLE else android.view.View.GONE
                pageSettings?.visibility = android.view.View.GONE
            }
        }
        tabBar.addView(tab("🎧 歌曲", false)); tabBar.addView(tab("💖 編輯", true))
        val settingsCard = card()
        settingsCard.addView(heading("⚙️ 設定"))
        val prefs = getSharedPreferences("musictag", MODE_PRIVATE)
        val lyricsDirIn = field("歌詞資料夾名（Download 下）").apply {
            setText(prefs.getString("lyrics_dir", "MusicTagLyrics")) }
        val minSecIn = field("掃描忽略秒數以下").apply {
            setText(prefs.getInt("min_sec", 30).toString()) }
        val tradSwitch = Switch(this).apply {
            text = "中文歌詞自動轉繁體"; textSize = 17f; setTextColor(ink)
            isChecked = prefs.getBoolean("to_trad", true)
            setPadding(8, 28, 8, 28) }
        val saveSettingsBtn = pillButton("💾 保存設定", deepPink)
        saveSettingsBtn.setOnClickListener {
            prefs.edit()
                .putString("lyrics_dir", lyricsDirIn.text.toString().trim().ifEmpty { "MusicTagLyrics" })
                .putInt("min_sec", minSecIn.text.toString().toIntOrNull() ?: 30)
                .putBoolean("to_trad", tradSwitch.isChecked).apply()
            status.text = "設定已保存 ✅"
        }
        settingsCard.addView(lyricsDirIn); settingsCard.addView(minSecIn)
        settingsCard.addView(tradSwitch); settingsCard.addView(saveSettingsBtn)
        pageSettings = settingsCard; settingsCard.visibility = android.view.View.GONE
        root.addView(settingsCard)
        val settingsTab = Button(this).apply {
            text = "⚙️ 設定"; textSize = 18f; isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(8, 0, 8, 0) }
            setPadding(0, 40, 0, 40)
            background = GradientDrawable().apply { setColor(pink); cornerRadius = 999f }
            setOnClickListener {
                listCard.visibility = android.view.View.GONE
                editCard.visibility = android.view.View.GONE
                settingsCard.visibility = android.view.View.VISIBLE
            }
        }
        tabBar.addView(settingsTab)
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(ScrollView(this).apply { addView(root) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        outer.addView(tabBar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(32, 16, 32, 32) })
        setContentView(outer)

        scanBtn.setOnClickListener { scanLocalSongs() }
        pickBtn.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, 1)
        }
        searchBtn.setOnClickListener { searchAll() }
        coverView.setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/*"; addCategory(Intent.CATEGORY_OPENABLE)
            }, 3)
        }
        saveBtn.setOnClickListener { saveTags() }

        // 第一次打開就主動要讀取音樂權限，不要等按掃描才發現沒權限
        if (!hasAudioPermission() && !audioPermAsked()) requestAudioPermission()
    }

    private fun audioPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasAudioPermission(): Boolean =
        ActivityCompat.checkSelfPermission(this, audioPermission()) ==
            PackageManager.PERMISSION_GRANTED

    private fun audioPermAsked(): Boolean =
        getSharedPreferences("musictag", MODE_PRIVATE).getBoolean("audio_perm_asked", false)

    private fun requestAudioPermission() {
        getSharedPreferences("musictag", MODE_PRIVATE).edit()
            .putBoolean("audio_perm_asked", true).apply()
        status.text = "先允許讀取音樂權限 🎧 允許後會自動掃描"
        ActivityCompat.requestPermissions(this, arrayOf(audioPermission()), 2)
    }

    /** 已被永久拒絕（系統不再跳窗）時，帶使用者去 App 設定頁手動開 */
    private fun openAppSettings() {
        status.text = "權限被關閉了 😢 在設定頁開啟「音樂和音訊」後回來再掃描"
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int,
            permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 2) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanLocalSongs()  // 授權後自動掃，不用再按一次
        } else if (!ActivityCompat.shouldShowRequestPermissionRationale(
                this, audioPermission())) {
            status.text = "沒有音樂權限掃不到歌 😢 再按一次掃描，我帶你去設定頁開啟"
        } else {
            status.text = "沒有音樂權限掃不到歌 😢 按掃描可以再授權一次"
        }
    }

    private fun scanLocalSongs() {
        if (!hasAudioPermission()) {
            // 問過且系統不再跳窗 = 永久拒絕，只能去設定頁開
            if (audioPermAsked() && !ActivityCompat.shouldShowRequestPermissionRationale(
                    this, audioPermission())) openAppSettings()
            else requestAudioPermission()
            return
        }
        status.text = "掃描中…"
        CoroutineScope(Dispatchers.Main).launch {
            val songs = withContext(Dispatchers.IO) {
                val list = mutableListOf<Song>()
                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                        MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM,
                        MediaStore.Audio.Media.DISPLAY_NAME),
                    "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} > ${getSharedPreferences("musictag", MODE_PRIVATE).getInt("min_sec", 30) * 1000}", null,
                    "${MediaStore.Audio.Media.TITLE} ASC"
                )?.use { c ->
                    while (c.moveToNext()) {  // 不設上限，掃全部
                        list.add(Song(c.getLong(0), c.getString(1) ?: "",
                            c.getString(2) ?: "", c.getString(3) ?: "",
                            c.getString(4) ?: ""))
                    }
                }
                list
            }
            localSongs = songs
            songList.removeAllViews()
            if (songs.isEmpty()) { status.text = "沒掃到本機音樂 🎧"; return@launch }
            status.text = "掃到 ${songs.size} 首，點一首載入 🎵"
            for (song in songs) {
                songList.addView(TextView(this@MainActivity).apply {
                    text = "🎵 ${song.title} — ${song.artist}《${song.album}》"; textSize = 15f; setTextColor(ink)
                    setPadding(28, 24, 28, 24)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFF5F8")); cornerRadius = 28f
                    }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 14) }
                    setOnLongClickListener {
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "audio/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }) }
                        true
                    }
                    setOnClickListener {
                        pageEdit?.visibility = android.view.View.VISIBLE; pageSongs?.visibility = android.view.View.GONE; pageSettings?.visibility = android.view.View.GONE
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                        loadSong(uri, song.fileName.ifEmpty { "${song.title}.mp3" })
                    }
                })
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 4) {  // 系統寫入授權（單首寫回）
            val uri = pendingWriteUri; pendingWriteUri = null
            if (resultCode == Activity.RESULT_OK && uri != null) retryWriteBack(uri)
            else status.text = "沒有寫入授權，原檔未改動 😢 標籤只留在快取副本"
            return
        }
        if (requestCode == 5) {  // 系統寫入授權（批次）
            val go = pendingBatchAfterConsent; pendingBatchAfterConsent = false
            if (resultCode == Activity.RESULT_OK && go) runBatchTag()
            else status.text = "沒有寫入授權，批次未執行 😢"
            return
        }
        if (requestCode == 3 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                contentResolver.openInputStream(uri)?.use { showCover(it.readBytes()) }
                status.text = "封面已換 💖 按寫回生效"
            }
            return
        }
        if (requestCode != 1 || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        runCatching {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        loadSong(uri, queryName(uri))
    }

    private fun loadSong(uri: Uri, name: String) {
        pickedUri = uri
        val ext = name.substringAfterLast('.', "mp3").ifEmpty { "mp3" }
        val tmp = File(cacheDir, "picked.$ext")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: run { status.text = "讀不到這個檔案 😢"; return }
        } catch (e: Exception) {
            status.text = "讀取失敗：${e.message}"; return
        }
        pickedFile = tmp
        pickedName = name.substringBeforeLast('.')
        try {
            val tag = AudioFileIO.read(tmp).tag
            titleIn.setText(tag?.getFirst(FieldKey.TITLE)?.ifEmpty { null }
                ?: name.substringBeforeLast('.'))
            artistIn.setText(tag?.getFirst(FieldKey.ARTIST) ?: "")
            albumIn.setText(tag?.getFirst(FieldKey.ALBUM) ?: "")
            yearIn.setText(tag?.getFirst(FieldKey.YEAR) ?: "")
            genreIn.setText(tag?.getFirst(FieldKey.GENRE) ?: "")
            trackIn.setText(tag?.getFirst(FieldKey.TRACK) ?: "")
            lyricsIn.setText(tag?.getFirst(FieldKey.LYRICS) ?: "")
            coverBytes = null; coverView.setImageBitmap(null)
            tag?.firstArtwork?.binaryData?.let { showCover(it) }
            status.text = "已選：$name 💕"
        } catch (e: Exception) {
            titleIn.setText(name.substringBeforeLast('.'))
            status.text = "已選：$name（標籤讀取失敗：${e.message}）"
        }
    }

    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(
                c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
        return "music.mp3"
    }

    private fun showCover(bytes: ByteArray) {
        coverBytes = bytes
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { coverView.setImageBitmap(it) }
    }




    private fun toTrad(t: String): String {
        if (t.isEmpty()) return t
        if (!getSharedPreferences("musictag", MODE_PRIVATE)
                .getBoolean("to_trad", true)) return t
        val simp = "爱国乐时来说这个为与对过还会后里么无开关发现点长门问间听见风云梦泪伤离别远边飞马鸟鱼龙凤红绿蓝黄银铁钱买卖书读写话语谁谢让给从当将应该样种条场处备复实际记怀恋愿岁颜顾头脸脚灵气声响静动轻难简单双错丽帅强热凉暖阴阳雾灯影镜窗墙桥车船伦飘荡尧迈钟兴杰纬经纪纲红纯线练组细织终绍绝统继绩绪续维综绿缤编缘缠"
        val trad = "愛國樂時來說這個為與對過還會後裡麼無開關發現點長門問間聽見風雲夢淚傷離別遠邊飛馬鳥魚龍鳳紅綠藍黃銀鐵錢買賣書讀寫話語誰謝讓給從當將應該樣種條場處備復實際記懷戀願歲顏顧頭臉腳靈氣聲響靜動輕難簡單雙錯麗帥強熱涼暖陰陽霧燈影鏡窗牆橋車船倫飄盪堯邁鐘興傑緯經紀綱紅純線練組細織終紹絕統繼績緒續維綜綠繽編緣纏"
        val sb = StringBuilder(t.length)
        for (c in t) { val i = simp.indexOf(c); sb.append(if (i >= 0) trad[i] else c) }
        return sb.toString()
    }

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url)
            .header("User-Agent", "MusicTag/1.0 (personal)").build())
            .execute().use { it.body?.string() ?: "" }

    private fun searchAll() {
        val title = titleIn.text.toString().trim()
        val artist = artistIn.text.toString().trim()
        if (title.isEmpty()) { status.text = "先填歌名 🎵"; return }
        status.text = "多源搜尋中… 🔍"
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val r = withContext(Dispatchers.IO) { fetchSources(title, artist) }
                if (r.title.isNotEmpty()) titleIn.setText(r.title)
                if (r.artist.isNotEmpty()) artistIn.setText(r.artist)
                if (r.album.isNotEmpty()) albumIn.setText(r.album)
                if (r.year.isNotEmpty()) yearIn.setText(r.year)
                if (r.genre.isNotEmpty()) genreIn.setText(r.genre)
                if (r.track.isNotEmpty()) trackIn.setText(r.track)
                if (r.lyrics.isNotEmpty()) lyricsIn.setText(r.lyrics)
                r.cover?.let { showCover(it) }
                showCandidates(title, artist)
                status.text = if (r.sources.isEmpty()) "沒搜到結果 😢 換個歌名試試"
                    else "搜尋完成 ✅ 來源：${r.sources.joinToString("、")}（下方可換候選）"
            } catch (e: Exception) {
                status.text = "搜尋失敗：${e.message}"
            }
        }
    }

    /** iTunes 前 5 筆候選，點選套用 */
    private fun showCandidates(title: String, artist: String) {
        CoroutineScope(Dispatchers.Main).launch {
            val items = withContext(Dispatchers.IO) {
                runCatching {
                    val q = URLEncoder.encode("$title $artist", "UTF-8")
                    val arr = JSONObject(get(
                        "https://itunes.apple.com/search?term=$q&media=music&limit=5&country=TW&lang=zh_tw"))
                        .getJSONArray("results")
                    (0 until arr.length()).map { arr.getJSONObject(it) }
                }.getOrDefault(emptyList())
            }
            candidateList.removeAllViews()
            for (o in items) {
                candidateList.addView(TextView(this@MainActivity).apply {
                    text = "🎵 ${o.optString("trackName")} — ${o.optString("artistName")}《${o.optString("collectionName")}》"
                    textSize = 14f; setTextColor(ink); setPadding(28, 22, 28, 22)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FFF5F8")); cornerRadius = 28f
                    }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, 12) }
                    setOnClickListener {
                        titleIn.setText(o.optString("trackName"))
                        artistIn.setText(o.optString("artistName"))
                        albumIn.setText(o.optString("collectionName"))
                        yearIn.setText(o.optString("releaseDate").take(4))
                        genreIn.setText(o.optString("primaryGenreName"))
                        val art = o.optString("artworkUrl100").replace("100x100", "600x600")
                        if (art.isNotEmpty()) CoroutineScope(Dispatchers.Main).launch {
                            runCatching {
                                val bytes = withContext(Dispatchers.IO) {
                                    client.newCall(Request.Builder().url(art).build())
                                        .execute().use { it.body?.bytes() }
                                }
                                bytes?.let { showCover(it) }
                            }
                        }
                        status.text = "已套用候選 💕 再按搜尋補歌詞"
                    }
                })
            }
        }
    }

    /** 批次補標籤：先一次要齊全部歌曲的寫入授權（Android 11+ 規定），再逐首搜尋寫回 */
    private fun batchTag() {
        if (localSongs.isEmpty()) { status.text = "先掃描本機音樂 🎧"; return }
        if (Build.VERSION.SDK_INT >= 30) {
            val uris = localSongs.map { song -> ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id) }
            pendingBatchAfterConsent = true
            status.text = "先允許寫入這些歌曲，批次才改得了標籤 🎧"
            runCatching {
                startIntentSenderForResult(
                    MediaStore.createWriteRequest(contentResolver, uris).intentSender,
                    5, null, 0, 0, 0)
            }.onFailure { pendingBatchAfterConsent = false; runBatchTag() }
            return
        }
        runBatchTag()
    }

    private fun runBatchTag() {
        status.text = "批次補標籤中… 共 ${localSongs.size} 首 ✨"
        CoroutineScope(Dispatchers.Main).launch {
            var done = 0; var ok = 0
            for (chunk in localSongs.chunked(6)) {
                val results = chunk.map { song ->
                    async(Dispatchers.IO) {
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                        runCatching {
                            val tmp = File(cacheDir, "batch-${song.id}.mp3")
                            contentResolver.openInputStream(uri)?.use { input ->
                                tmp.outputStream().use { input.copyTo(it) }
                            } ?: return@runCatching false
                            val audio = AudioFileIO.read(tmp)
                            val tag = audio.tagOrCreateAndSetDefault
                            val complete = tag.getFirst(FieldKey.TITLE).isNotEmpty() &&
                                tag.getFirst(FieldKey.ARTIST).isNotEmpty() &&
                                tag.getFirst(FieldKey.ALBUM).isNotEmpty() &&
                                tag.firstArtwork != null
                            if (complete) { tmp.delete(); return@runCatching true }
                            val r = fetchSources(song.title, song.artist)
                            if (r.sources.isEmpty()) { tmp.delete(); return@runCatching false }
                            if (r.title.isNotEmpty()) tag.setField(FieldKey.TITLE, r.title)
                            if (r.artist.isNotEmpty()) tag.setField(FieldKey.ARTIST, r.artist)
                            if (r.album.isNotEmpty()) tag.setField(FieldKey.ALBUM, r.album)
                            if (r.year.isNotEmpty()) tag.setField(FieldKey.YEAR, r.year)
                            if (r.genre.isNotEmpty()) tag.setField(FieldKey.GENRE, r.genre)
                            r.cover?.let { bytes ->
                                val img = File(cacheDir, "cover-${song.id}.jpg")
                                    .apply { writeBytes(bytes) }
                                tag.deleteArtworkField()
                                tag.setField(ArtworkFactory.createArtworkFromFile(img))
                                img.delete()
                            }
                            audio.commit()
                            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                                tmp.inputStream().use { it.copyTo(out) }
                            } ?: return@runCatching false
                            tmp.delete()
                            if (r.lyrics.isNotEmpty())
                                saveLyricsLrc(song.fileName.substringBeforeLast('.')
                                    .ifEmpty { song.title.ifEmpty { r.title } }, r.lyrics)
                            true
                        }.getOrDefault(false)
                    }
                }.awaitAll()
                done += results.size; ok += results.count { it }
                status.text = "批次補標籤中… $done/${localSongs.size}（成功 $ok）✨"
            }
            status.text = "批次完成 ✅ 成功 $ok/${localSongs.size}，歌詞在 Download/${lyricsDir()} 🎤"
        }
    }

    /** 批次匹配歌詞：只存同名 .lrc，不改標籤 */
    private fun batchLyrics() {
        if (localSongs.isEmpty()) { status.text = "先掃描本機音樂 🎧"; return }
        status.text = "批次匹配歌詞中… 共 ${localSongs.size} 首 🎤"
        CoroutineScope(Dispatchers.Main).launch {
            val existing = withContext(Dispatchers.IO) { existingLyricsNames() }
            // 同檔名（不同資料夾的同名歌）只存一份 .lrc，先合併避免數量對不上
            val unique = localSongs.distinctBy {
                it.fileName.substringBeforeLast('.').ifEmpty { it.title } }
            val merged = localSongs.size - unique.size
            var done = 0; var added = 0; var skipped = 0; var failed = 0
            for (chunk in unique.chunked(8)) {
                val results = chunk.map { song ->
                    async(Dispatchers.IO) {
                        runCatching {
                            val base = song.fileName.substringBeforeLast('.')
                                .ifEmpty { song.title }
                            if (base in existing) return@runCatching 2
                            val lyrics = lyricsWithHeader(song.title, song.artist, song.album,
                                fetchLyrics(song.title, song.artist))
                            if (lyrics.isEmpty()) 0
                            else if (saveLyricsLrc(base, lyrics) != null) 1 else 0
                        }.getOrDefault(0)
                    }
                }.awaitAll()
                done += results.size
                added += results.count { it == 1 }
                skipped += results.count { it == 2 }
                failed += results.count { it == 0 }
                status.text = "批次匹配歌詞中… $done/${unique.size}（新增 $added、已有 $skipped）🎤"
            }
            status.text = "歌詞批次完成 ✅ 新增 $added、已有跳過 $skipped、" +
                "沒找到 $failed" + (if (merged > 0) "、同名合併 $merged" else "") +
                "，在 Download/${lyricsDir()} 🎤"
        }
    }

    private fun existingLyricsNames(): Set<String> {
        if (Build.VERSION.SDK_INT < 29) return emptySet()
        val names = mutableSetOf<String>()
        runCatching {
            contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.DATA),
                "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("Download/${lyricsDir()}%"), null)?.use { c ->
                while (c.moveToNext()) {
                    val data = c.getString(2)
                    // 資料夾被刪掉後 MediaStore 會留殭屍紀錄，檔案不在就不算已有、順手清掉
                    if (data.isNullOrEmpty() || !File(data).exists()) {
                        runCatching { contentResolver.delete(ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)),
                            null, null) }
                    } else {
                        c.getString(1)?.let { names.add(it.removeSuffix(".lrc")) }
                    }
                }
            }
        }
        return names
    }

    /** 只抓歌詞（LRCLIB 優先、lyrics.ovh 兜底），批次歌詞不用等標籤源 */
    private fun fetchLyrics(title: String, artist: String): String {
        var lyrics = ""
        runCatching {
            val t = URLEncoder.encode(title, "UTF-8")
            val a = URLEncoder.encode(artist, "UTF-8")
            val arr = JSONArray(get("https://lrclib.net/api/search?track_name=$t&artist_name=$a"))
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                lyrics = toTrad(o.optString("syncedLyrics").ifEmpty { o.optString("plainLyrics") })
            }
        }
        if (lyrics.isEmpty()) runCatching {
            val a = URLEncoder.encode(artist, "UTF-8")
            val t = URLEncoder.encode(title, "UTF-8")
            lyrics = toTrad(JSONObject(get("https://api.lyrics.ovh/v1/$a/$t"))
                .optString("lyrics"))
        }
        return lyrics
    }

    data class Song(val id: Long, val title: String, val artist: String,
                    val album: String, val fileName: String)

    private fun lyricsDir(): String =
        getSharedPreferences("musictag", MODE_PRIVATE)
            .getString("lyrics_dir", "MusicTagLyrics")?.trim()
            ?.ifEmpty { "MusicTagLyrics" } ?: "MusicTagLyrics"

    data class Result(var title: String = "", var artist: String = "", var album: String = "",
                      var year: String = "", var genre: String = "", var track: String = "",
                      var lyrics: String = "", var cover: ByteArray? = null,
                      val sources: MutableList<String> = mutableListOf())

    private fun fetchSources(title: String, artist: String): Result {
        fetchCache["$title|$artist"]?.let { return it }
        val r = Result()
        val lyricsFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            fetchLyrics(title, artist) }
        val q = URLEncoder.encode("$title $artist", "UTF-8")
        runCatching {
            val arr = JSONObject(get("https://itunes.apple.com/search?term=$q&media=music&limit=1&country=TW&lang=zh_tw"))
                .getJSONArray("results")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                r.title = o.optString("trackName"); r.artist = o.optString("artistName")
                r.album = o.optString("collectionName")
                r.year = o.optString("releaseDate").take(4)
                r.genre = o.optString("primaryGenreName")
                val tn = o.optInt("trackNumber", 0)
                if (tn > 0) r.track = tn.toString()
                val art = o.optString("artworkUrl100").replace("100x100", "600x600")
                if (art.isNotEmpty()) r.cover = client.newCall(Request.Builder().url(art).build())
                    .execute().use { it.body?.bytes() }
                r.sources.add("iTunes")
            }
        }
        if (r.album.isEmpty() || r.cover == null) runCatching {
            val arr = JSONObject(get("https://api.deezer.com/search?q=$q&limit=1")).getJSONArray("data")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                if (r.title.isEmpty()) r.title = o.optString("title")
                if (r.artist.isEmpty()) r.artist = o.getJSONObject("artist").optString("name")
                val alb = o.getJSONObject("album")
                if (r.album.isEmpty()) r.album = alb.optString("title")
                if (r.cover == null) alb.optString("cover_big").takeIf { it.isNotEmpty() }?.let { u ->
                    r.cover = client.newCall(Request.Builder().url(u).build())
                        .execute().use { it.body?.bytes() }
                }
                r.sources.add("Deezer")
            }
        }
        if (r.album.isEmpty()) runCatching {
            val mq = URLEncoder.encode("recording:\"$title\" AND artist:\"$artist\"", "UTF-8")
            val arr = JSONObject(get(
                "https://musicbrainz.org/ws/2/recording/?query=$mq&fmt=json&limit=1"))
                .getJSONArray("recordings")
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                if (r.title.isEmpty()) r.title = o.optString("title")
                o.optJSONArray("releases")?.optJSONObject(0)?.let {
                    r.album = it.optString("title")
                    if (r.year.isEmpty()) r.year = it.optString("date").take(4)
                }
                r.sources.add("MusicBrainz")
            }
        }
        r.lyrics = runCatching {
            lyricsFuture.get(15, TimeUnit.SECONDS) }.getOrDefault("")
        if (r.lyrics.isNotEmpty()) r.lyrics = lyricsWithHeader(
            r.title.ifEmpty { title }, r.artist.ifEmpty { artist }, r.album, r.lyrics)
        if (r.lyrics.isNotEmpty()) r.sources.add("LRCLIB")
        if (r.sources.isNotEmpty()) fetchCache["$title|$artist"] = r
        return r
    }


    data class Credits(var lyricist: String = "", var composer: String = "",
                       var arranger: String = "", var producer: String = "")

    private fun cleanName(raw: String): String =
        toTrad(raw.replace(Regex("\\[\\[(?:[^\\]|]+\\|)?([^\\]]+)\\]\\]"), "$1")
            .replace(Regex("<[^>]+>"), "").replace("''" + "'", "").trim()
            .trim('[', ']', ' ', '、', ','))

    /** 多源查詞曲作者：中文維基（專輯曲目表/歌曲頁）＋ MusicBrainz 作品關係，名字照原名、簡體轉繁 */
    private fun fetchCredits(title: String, artist: String, album: String): Credits {
        val c = Credits()
        val wikiFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { creditsFromWiki(title, artist, album) }.getOrNull() }
        val mbFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { creditsFromMusicBrainz(title, artist) }.getOrNull() }
        listOf(wikiFuture, mbFuture).forEach { f ->
            runCatching { f.get(12, TimeUnit.SECONDS) }.getOrNull()?.let { o ->
                if (c.lyricist.isEmpty()) c.lyricist = o.lyricist
                if (c.composer.isEmpty()) c.composer = o.composer
                if (c.arranger.isEmpty()) c.arranger = o.arranger
                if (c.producer.isEmpty()) c.producer = o.producer
            }
        }
        return c
    }

    private fun wikiWikitext(page: String): String {
        val p = URLEncoder.encode(page, "UTF-8")
        val o = JSONObject(get(
            "https://zh.wikipedia.org/w/api.php?action=parse&page=$p&prop=wikitext&format=json"))
        return o.optJSONObject("parse")?.optJSONObject("wikitext")?.optString("*") ?: ""
    }

    private fun creditsFromWiki(title: String, artist: String, album: String): Credits? {
        val c = Credits()
        if (album.isNotEmpty()) runCatching {
            val wt = wikiWikitext(album)
            val titleRe = Regex("\\|\\s*title(\\d+)\\s*=\\s*(.+)")
            for (m in titleRe.findAll(wt)) {
                if (cleanName(m.groupValues[2]) == toTrad(title)) {
                    val n = m.groupValues[1]
                    fun field(name: String): String =
                        Regex("\\|\\s*$name$n\\s*=\\s*(.+)").find(wt)
                            ?.groupValues?.get(1)?.let { cleanName(it) } ?: ""
                    c.lyricist = field("lyrics"); c.composer = field("music")
                    c.arranger = field("arranger")
                    break
                }
            }
            fun allField(name: String): String =
                Regex("\\|\\s*all_$name\\s*=\\s*(.+)").find(wt)
                    ?.groupValues?.get(1)?.let { cleanName(it) } ?: ""
            if (c.composer.isEmpty()) c.composer = allField("music")
            if (c.lyricist.isEmpty()) c.lyricist = allField("lyrics")
            if (c.arranger.isEmpty()) c.arranger = allField("arranger")
            c.producer = allField("producer")
        }
        if (c.lyricist.isEmpty() && c.composer.isEmpty()) runCatching {
            val q = URLEncoder.encode("$title $artist 歌曲", "UTF-8")
            val arr = JSONObject(get(
                "https://zh.wikipedia.org/w/api.php?action=query&list=search&srsearch=$q&format=json&srlimit=1"))
                .optJSONObject("query")?.optJSONArray("search")
            val page = arr?.optJSONObject(0)?.optString("title") ?: ""
            if (page.isNotEmpty()) {
                val wt = wikiWikitext(page)
                fun field(vararg names: String): String {
                    for (name in names) Regex("\\|\\s*$name\\s*=\\s*(.+)").find(wt)
                        ?.groupValues?.get(1)?.let { return cleanName(it) }
                    return ""
                }
                c.lyricist = field("lyrics", "作詞", "填詞")
                c.composer = field("music", "composer", "作曲")
                c.arranger = field("arranger", "編曲")
                c.producer = field("producer", "製作人")
            }
        }
        return if (c.lyricist.isEmpty() && c.composer.isEmpty() &&
            c.arranger.isEmpty() && c.producer.isEmpty()) null else c
    }

    private fun creditsFromMusicBrainz(title: String, artist: String): Credits? {
        val c = Credits()
        val mq = URLEncoder.encode("recording:\"$title\" AND artist:\"$artist\"", "UTF-8")
        val recs = JSONObject(get(
            "https://musicbrainz.org/ws/2/recording/?query=$mq&fmt=json&limit=1"))
            .optJSONArray("recordings") ?: return null
        val recId = recs.optJSONObject(0)?.optString("id") ?: return null
        if (recId.isEmpty()) return null
        val rels = JSONObject(get(
            "https://musicbrainz.org/ws/2/recording/$recId?inc=work-rels&fmt=json"))
            .optJSONArray("relations") ?: return null
        var workId = ""
        for (i in 0 until rels.length()) {
            val rel = rels.getJSONObject(i)
            if (rel.optString("target-type") == "work")
                workId = rel.optJSONObject("work")?.optString("id") ?: ""
        }
        if (workId.isEmpty()) return null
        val wrels = JSONObject(get(
            "https://musicbrainz.org/ws/2/work/$workId?inc=artist-rels&fmt=json"))
            .optJSONArray("relations") ?: return null
        for (i in 0 until wrels.length()) {
            val rel = wrels.getJSONObject(i)
            val name = rel.optJSONObject("artist")?.optString("name") ?: continue
            when (rel.optString("type")) {
                "lyricist", "writer" -> if (c.lyricist.isEmpty()) c.lyricist = name
                "composer" -> if (c.composer.isEmpty()) c.composer = name
                "arranger" -> if (c.arranger.isEmpty()) c.arranger = name
            }
        }
        return if (c.lyricist.isEmpty() && c.composer.isEmpty() &&
            c.arranger.isEmpty()) null else c
    }

    /** 歌詞檔頭：歌名/歌手/專輯＋詞曲作者，查不到的不寫、不亂填 */
    private fun lyricsWithHeader(title: String, artist: String, album: String,
                                 lyrics: String): String {
        if (lyrics.isEmpty()) return lyrics
        val c = runCatching { fetchCredits(title, artist, album) }
            .getOrDefault(Credits())
        val head = StringBuilder()
        if (title.isNotEmpty()) head.append("[ti:$title]\n")
        if (artist.isNotEmpty()) head.append("[ar:$artist]\n")
        if (album.isNotEmpty()) head.append("[al:$album]\n")
        if (c.lyricist.isNotEmpty()) head.append("[00:00.00]作詞：${c.lyricist}\n")
        if (c.composer.isNotEmpty()) head.append("[00:00.00]作曲：${c.composer}\n")
        if (c.arranger.isNotEmpty()) head.append("[00:00.00]編曲：${c.arranger}\n")
        if (c.producer.isNotEmpty()) head.append("[00:00.00]製作人：${c.producer}\n")
        return head.toString() + lyrics
    }

    /**
     * 歌詞存本地 .lrc（Download/MusicTagLyrics/歌名.lrc），不寫入 mp3。
     * Android 10+ 直接寫 Download 路徑會被系統擋，改走 MediaStore Downloads，
     * 不需任何儲存權限；同名舊檔先刪再寫，保證是最新歌詞。
     */
    private fun saveLyricsLrc(rawName: String, text: String): String? {
        val name = rawName.trim().ifEmpty { "lyrics" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".lrc"
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val rel = "Download/${lyricsDir()}/"
                contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                    arrayOf(name, "Download/${lyricsDir()}%"), null)?.use { c ->
                    while (c.moveToNext()) runCatching {
                        contentResolver.delete(ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)),
                            null, null)
                    }
                }
                val uri = contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                        put(MediaStore.Downloads.RELATIVE_PATH, rel)
                    }) ?: return@runCatching null
                contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(text.toByteArray(Charsets.UTF_8))
                } ?: return@runCatching null
                "Download/${lyricsDir()}/$name"
            } else {
                val dir = File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), lyricsDir())
                dir.mkdirs()
                val f = File(dir, name)
                f.writeText(text)
                f.absolutePath
            }
        }.getOrNull()
    }

    private fun saveTags() {
        val f = pickedFile ?: run { status.text = "先選一首歌 🎵"; return }
        val uri = pickedUri
        status.text = "寫入中… 💾"
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val wroteBack = withContext(Dispatchers.IO) {
                    val audio = AudioFileIO.read(f)
                    val tag = audio.tagOrCreateAndSetDefault
                    tag.setField(FieldKey.TITLE, titleIn.text.toString())
                    tag.setField(FieldKey.ARTIST, artistIn.text.toString())
                    tag.setField(FieldKey.ALBUM, albumIn.text.toString())
                    if (yearIn.text.isNotEmpty()) tag.setField(FieldKey.YEAR, yearIn.text.toString())
                    if (genreIn.text.isNotEmpty()) tag.setField(FieldKey.GENRE, genreIn.text.toString())
                    if (trackIn.text.isNotEmpty()) tag.setField(FieldKey.TRACK, trackIn.text.toString())
                    // 歌詞不寫入 mp3，改存本地 .lrc（見 saveLyricsLrc）
                    coverBytes?.let { bytes ->
                        val img = File(cacheDir, "cover.jpg").apply { writeBytes(bytes) }
                        tag.deleteArtworkField()
                        tag.setField(ArtworkFactory.createArtworkFromFile(img))
                    }
                    audio.commit()
                    if (uri == null) false else try {
                        contentResolver.openOutputStream(uri, "wt")?.use { out ->
                            f.inputStream().use { it.copyTo(out) }
                        } ?: throw IllegalStateException("provider 不給寫入")
                        true
                    } catch (e: SecurityException) {
                        // Android 11+：改別的 App 的歌要使用者在系統窗按允許
                        if (Build.VERSION.SDK_INT >= 30 &&
                                e is RecoverableSecurityException) {
                            pendingWriteUri = uri
                            withContext(Dispatchers.Main) {
                                runCatching {
                                    startIntentSenderForResult(
                                        e.userAction.actionIntent.intentSender,
                                        4, null, 0, 0, 0)
                                }.onFailure { pendingWriteUri = null }
                            }
                        }
                        false
                    } catch (e: Exception) { false }
                }
                val lrcPath = if (lyricsIn.text.isNotEmpty())
                    withContext(Dispatchers.IO) {
                        saveLyricsLrc(pickedName.ifEmpty { titleIn.text.toString() }, lyricsIn.text.toString())
                    } else null
                status.text = (when {
                    wroteBack -> "標籤寫回原檔案完成 ✅"
                    pendingWriteUri != null -> "等你按系統窗的「允許」，才寫得回原檔案 🎧"
                    else -> "標籤只寫入快取副本，原檔未改動（來源唯讀）😢"
                }) + (if (lrcPath != null) "\n歌詞已存本地 .lrc：$lrcPath 🎤" else "")
            } catch (e: Exception) {
                status.text = "寫入失敗：${e.message}"
            }
        }
    }

    /** 系統寫入授權通過後，把已改好的快取副本寫回原檔案 */
    private fun retryWriteBack(uri: Uri) {
        val f = pickedFile ?: return
        status.text = "寫回原檔案中… 💾"
        CoroutineScope(Dispatchers.Main).launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        f.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("provider 不給寫入")
                    true
                }.getOrDefault(false)
            }
            status.text = if (ok) "標籤寫回原檔案完成 ✅💕"
                else "寫回還是失敗 😢 原檔未改動，標籤只留在快取副本"
        }
    }
}
