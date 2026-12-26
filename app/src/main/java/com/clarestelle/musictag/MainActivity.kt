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
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.core.app.ActivityCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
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
        .callTimeout(25, TimeUnit.SECONDS)  // 單一請求整體上限，避免某個源卡住整首歌
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 32; maxRequestsPerHost = 16
        }).build()
    private val fetchCache = java.util.concurrent.ConcurrentHashMap<String, Result>()
    // 各來源平行查詢專用執行緒池。不能用 ForkJoin commonPool：阻塞式網路請求會把它餓死
    private val ioPool = java.util.concurrent.Executors.newCachedThreadPool()
    // MusicBrainz 要求約每秒 1 次請求，全域排隊遵守
    private val mbLock = Any()
    private var mbLastCall = 0L
    private fun mbWait() = synchronized(mbLock) {
        val wait = mbLastCall + 1100 - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        mbLastCall = System.currentTimeMillis()
    }

    private lateinit var status: TextView
    private lateinit var songAdapter: SongAdapter
    private lateinit var navBar: com.google.android.material.bottomnavigation.BottomNavigationView
    private var currentPage = -1
    private var syncingNav = false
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun heading(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 20f
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
        setPadding(0, 0, 0, dp(12))
    }

    private fun field(hint: String): EditText {
        val input = TextInputEditText(this).apply { textSize = 16f }
        val layout = TextInputLayout(this, null,
            com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            this.hint = hint
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, 0, 0, dp(12)) }
            addView(input)
        }
        input.tag = layout
        return input
    }

    private fun fieldView(input: EditText): android.view.View =
        (input.tag as? android.view.View) ?: input

    private fun pillButton(text: String, color: Int): Button =
        MaterialButton(this).apply {
            this.text = text; textSize = 16f; isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, dp(4), 0, dp(4)) }
            setPadding(0, dp(14), 0, dp(14))
        }

    private fun showPage(page: Int) {
        if (syncingNav) return
        currentPage = page
        pageSongs?.visibility = if (page == 0) android.view.View.VISIBLE else android.view.View.GONE
        pageEdit?.visibility = if (page == 1) android.view.View.VISIBLE else android.view.View.GONE
        pageSettings?.visibility = if (page == 2) android.view.View.VISIBLE else android.view.View.GONE
        if (::navBar.isInitialized) {
            syncingNav = true
            navBar.selectedItemId = page + 1
            syncingNav = false
        }
    }

    /** 歌曲列表：RecyclerView 標準列表，點按進編輯、長按試聽 */
    inner class SongAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<Any> = emptyList()
        fun submit(list: List<Any>) { items = list; notifyDataSetChanged() }
        override fun getItemViewType(position: Int) = if (items[position] is Song) 1 else 0
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int):
                RecyclerView.ViewHolder {
            if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(-1, -2)
                    setPadding(dp(16), dp(14), dp(16), dp(14)); textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                }
                return object : RecyclerView.ViewHolder(tv) {}
            }
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                val out = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                setBackgroundResource(out.resourceId)
                isClickable = true; isFocusable = true
            }
            val cover = ImageView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#FCE4EC"))
            }
            val texts = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                    setMargins(dp(14), 0, dp(8), 0) }
            }
            val title = TextView(parent.context).apply {
                textSize = 16f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val sub = TextView(parent.context).apply {
                textSize = 14f; maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                alpha = 0.65f
            }
            texts.addView(title); texts.addView(sub)
            val dur = TextView(parent.context).apply { textSize = 13f; alpha = 0.65f }
            row.addView(cover); row.addView(texts); row.addView(dur)
            row.tag = arrayOf(cover, title, sub, dur)
            return object : RecyclerView.ViewHolder(row) {}
        }
        private val coverCache = android.util.LruCache<Long, android.graphics.Bitmap>(128)
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is Song -> {
                    @Suppress("UNCHECKED_CAST")
                    val parts = holder.itemView.tag as Array<android.view.View>
                    val cover = parts[0] as ImageView
                    (parts[1] as TextView).text = item.title
                    (parts[2] as TextView).text = "${item.artist} · ${item.album}"
                    val sec = (item.durationMs / 1000).toInt()
                    (parts[3] as TextView).text =
                        if (sec > 0) "%d:%02d".format(sec / 60, sec % 60) else ""
                    cover.setImageBitmap(null)
                    cover.tag = item.id
                    val cached = coverCache.get(item.id)
                    if (cached != null) cover.setImageBitmap(cached)
                    else CoroutineScope(Dispatchers.IO).launch {
                        val bmp = runCatching {
                            contentResolver.loadThumbnail(
                                ContentUris.withAppendedId(
                                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, item.id),
                                android.util.Size(160, 160), null)
                        }.getOrNull() ?: runCatching {
                            val artUri = ContentUris.withAppendedId(
                                Uri.parse("content://media/external/audio/albumart"),
                                item.albumId)
                            contentResolver.openInputStream(artUri)?.use {
                                android.graphics.BitmapFactory.decodeStream(it) }
                        }.getOrNull()
                        if (bmp != null) {
                            coverCache.put(item.id, bmp)
                            withContext(Dispatchers.Main) {
                                if (cover.tag == item.id) cover.setImageBitmap(bmp)
                            }
                        }
                    }
                    holder.itemView.setOnClickListener {
                        showPage(1)
                        loadSong(ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, item.id),
                            item.fileName.ifEmpty { "${item.title}.mp3" })
                    }
                    holder.itemView.setOnLongClickListener { v ->
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, item.id)
                        val options = arrayOf("編輯標籤", "試聽", "多源搜尋標籤/歌詞/封面", "歌曲詳情")
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(item.title)
                            .setItems(options) { _, which ->
                                when (which) {
                                    0 -> { showPage(1); loadSong(uri,
                                        item.fileName.ifEmpty { "${item.title}.mp3" }) }
                                    1 -> runCatching {
                                        startActivity(Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(uri, "audio/*")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }) }
                                    2 -> { showPage(1); loadSong(uri,
                                        item.fileName.ifEmpty { "${item.title}.mp3" })
                                        android.os.Handler(mainLooper).postDelayed(
                                            { searchAll() }, 800) }
                                    3 -> {
                                        val sec = (item.durationMs / 1000).toInt()
                                        MaterialAlertDialogBuilder(this@MainActivity)
                                            .setTitle("歌曲詳情")
                                            .setMessage("歌名：${item.title}\n歌手：${item.artist}\n" +
                                                "專輯：${item.album}\n檔名：${item.fileName}\n" +
                                                "時長：%d:%02d".format(sec / 60, sec % 60))
                                            .setPositiveButton("好", null).show()
                                    }
                                }
                            }.show()
                        true
                    }
                }
                else -> (holder.itemView as TextView).text = item.toString()
            }
        }
        private fun typefaceBold(tv: TextView) { tv.typeface = Typeface.DEFAULT_BOLD }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (getSharedPreferences("musictag", MODE_PRIVATE)
                .getBoolean("dynamic_color", true))
            DynamicColors.applyToActivityIfAvailable(this)
        applyThemeMode()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val toolbar = MaterialToolbar(this).apply {
            title = "音樂標籤"
            
        }
        status = TextView(this).apply {
            text = ""
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        // 歌曲頁：搜尋＋動作 chips＋下拉掃描＋RecyclerView
        val songsPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterIn = field("搜尋")
        songsPage.addView(fieldView(filterIn).apply {
            (layoutParams as LinearLayout.LayoutParams).setMargins(dp(16), dp(8), dp(16), 0)
        })
        var groupByAlbum = false
        val chips = ChipGroup(this).apply {
            isSingleLine = false
            setPadding(dp(16), 0, dp(16), dp(4))
        }
        fun actionChip(label: String, action: () -> Unit) {
            chips.addView(Chip(this).apply {
                text = label; isCheckable = false
                setOnClickListener { action() }
            })
        }
        actionChip("掃描") { scanLocalSongs() }
        actionChip("分組") {
            groupByAlbum = !groupByAlbum
            val groups = localSongs.groupBy { song ->
                if (groupByAlbum) song.album.ifEmpty { "未知專輯" }
                else song.artist.ifEmpty { "未知歌手" } }
            val items = mutableListOf<Any>()
            for ((g, songs) in groups.toSortedMap()) {
                items.add("$g（${songs.size} 首）"); items.addAll(songs)
            }
            songAdapter.submit(items)
            status.text = if (groupByAlbum) "專輯分組" else "歌手分組"
        }
        actionChip("批次標籤") { batchTag() }
        actionChip("批次歌詞") { batchLyrics() }
        songsPage.addView(chips)
        songAdapter = SongAdapter()
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = songAdapter
            setHasFixedSize(true)
            addItemDecoration(DividerItemDecoration(context, DividerItemDecoration.VERTICAL))
        }
        val swipe = SwipeRefreshLayout(this).apply {
            addView(recycler)
            setOnRefreshListener { scanLocalSongs(); isRefreshing = false }
        }
        songsPage.addView(swipe, LinearLayout.LayoutParams(-1, 0, 1f))
        pageSongs = songsPage
        filterIn.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                val q = e?.toString()?.trim()?.lowercase() ?: ""
                songAdapter.submit(if (q.isEmpty()) localSongs else localSongs.filter {
                    it.title.lowercase().contains(q) || it.artist.lowercase().contains(q) ||
                        it.album.lowercase().contains(q) })
            }
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
        })

        // 編輯頁
        val editCard = card()
        coverView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(140))
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "封面，點按換圖"
        }
        val coverCard = MaterialCardView(this).apply {
            radius = dp(16).toFloat(); cardElevation = dp(2).toFloat()
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                setMargins(0, 0, dp(12), 0) }
            addView(coverView)
        }
        titleIn = field("歌名"); artistIn = field("歌手"); albumIn = field("專輯")
        yearIn = field("年份"); genreIn = field("曲風"); trackIn = field("曲號")
        lyricsIn = field("歌詞").apply {
            minLines = 5; maxLines = 8; gravity = Gravity.TOP
            isVerticalScrollBarEnabled = true
            movementMethod = android.text.method.ScrollingMovementMethod()
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true); false
            }
        }
        val pickBtn = pillButton("選檔案", pink)
        val searchBtn = pillButton("多源搜尋", deepPink)
        val saveBtn = pillButton("寫回", purple)
        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, 0, 0, dp(12)) }
        }
        headRow.addView(coverCard)
        val headCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        headCol.addView(fieldView(titleIn)); headCol.addView(fieldView(artistIn))
        headRow.addView(headCol)
        editCard.addView(headRow)
        editCard.addView(fieldView(albumIn))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(yearIn, genreIn, trackIn).forEach {
            fieldView(it).layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(4), 0, dp(4), dp(12)) }
            row.addView(fieldView(it))
        }
        editCard.addView(row)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(pickBtn, searchBtn).forEach {
            it.layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                setMargins(dp(4), 0, dp(4), dp(12)) }
            btnRow.addView(it)
        }
        editCard.addView(btnRow)
        candidateList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        editCard.addView(candidateList)
        editCard.addView(fieldView(lyricsIn)); editCard.addView(saveBtn)
        val editScroll = ScrollView(this).apply { addView(editCard) }
        pageEdit = editScroll; editScroll.visibility = android.view.View.GONE

        // 設定頁
        val settingsCard = card()
        val prefs = getSharedPreferences("musictag", MODE_PRIVATE)
        fun section(t: String) = TextView(this).apply {
            text = t; textSize = 14f; alpha = 0.6f
            setPadding(0, dp(16), 0, dp(4))
        }
        val switches = mutableMapOf<String, MaterialSwitch>()
        fun opt(key: String, label: String, def: Boolean = true): MaterialSwitch =
            MaterialSwitch(this).apply {
                text = label; textSize = 16f
                isChecked = prefs.getBoolean(key, def)
                setPadding(0, dp(10), 0, dp(10))
                switches[key] = this
                setOnCheckedChangeListener { _, checked ->
                    getSharedPreferences("musictag", MODE_PRIVATE).edit()
                        .putBoolean(key, checked).apply()
                }
            }
        val lyricsDirIn = field("歌詞資料夾").apply {
            setText(prefs.getString("lyrics_dir", "MusicTagLyrics")) }
        val minSecIn = field("忽略秒數").apply {
            setText(prefs.getInt("min_sec", 30).toString()) }
        val parallelIn = field("批次並發數").apply {
            setText(prefs.getInt("parallel", 6).toString()) }
        val sortIn = field("排序：歌名/歌手/專輯").apply {
            setText(prefs.getString("sort_by", "歌名")) }
        val themeIn = field("外觀：跟系統/淺色/深色").apply {
            setText(prefs.getString("theme_mode", "跟系統")) }
        fun autoSave() {
            prefs.edit()
                .putString("lyrics_dir", lyricsDirIn.text.toString().trim().ifEmpty { "MusicTagLyrics" })
                .putInt("min_sec", minSecIn.text.toString().toIntOrNull() ?: 30)
                .putInt("parallel", (parallelIn.text.toString().toIntOrNull() ?: 6).coerceIn(1, 16))
                .putString("sort_by", sortIn.text.toString().trim().ifEmpty { "歌名" })
                .putString("theme_mode", themeIn.text.toString().trim().ifEmpty { "跟系統" })
                .apply()
            applyThemeMode()
        }
        listOf(lyricsDirIn, minSecIn, parallelIn, sortIn, themeIn).forEach { f ->
            f.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(t: android.text.Editable?) { autoSave() }
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        settingsCard.addView(section("歌詞"))
        settingsCard.addView(fieldView(lyricsDirIn))
        settingsCard.addView(opt("to_trad", "歌詞轉繁體"))
        settingsCard.addView(opt("lyrics_header", "歌詞加詞曲檔頭"))
        settingsCard.addView(opt("lyrics_ovh", "歌詞備援源 lyrics.ovh"))
        settingsCard.addView(section("標籤源"))
        settingsCard.addView(opt("src_itunes", "iTunes（台灣）"))
        settingsCard.addView(opt("src_deezer", "Deezer"))
        settingsCard.addView(opt("src_spotify", "Spotify"))
        settingsCard.addView(opt("src_youtube", "YouTube Music"))
        settingsCard.addView(opt("src_musicbrainz", "MusicBrainz"))
        settingsCard.addView(opt("src_netease", "網易雲"))
        settingsCard.addView(opt("src_kuwo", "酷我"))
        settingsCard.addView(opt("strict_match", "嚴格匹配（防亂配）"))
        settingsCard.addView(section("掃描與批次"))
        settingsCard.addView(fieldView(minSecIn))
        settingsCard.addView(fieldView(sortIn))
        settingsCard.addView(fieldView(parallelIn))
        settingsCard.addView(opt("auto_scan", "開啟自動掃描"))
        settingsCard.addView(opt("skip_complete", "批次跳過已完整歌曲"))
        settingsCard.addView(section("外觀"))
        settingsCard.addView(fieldView(themeIn))
        settingsCard.addView(opt("dynamic_color", "動態配色"))
        settingsCard.addView(section("匹配歷史"))
        val clearBtn = pillButton("清理匹配歷史", deepPink)
        clearBtn.setOnClickListener {
            clearMatchHistory()
            status.text = "匹配歷史已清理"
        }
        settingsCard.addView(clearBtn)
        settingsCard.addView(section("關於"))
        val checkBtn = pillButton("檢查更新", deepPink)
        checkBtn.setOnClickListener { checkUpdate() }
        settingsCard.addView(checkBtn)
        val logBtn = pillButton("更新日誌", deepPink)
        logBtn.setOnClickListener { showChangelog() }
        settingsCard.addView(logBtn)
        val settingsScroll = ScrollView(this).apply { addView(settingsCard) }
        pageSettings = settingsScroll; settingsScroll.visibility = android.view.View.GONE

        // 底部導覽（Material NavigationBar）
        navBar = BottomNavigationView(this).apply {
            menu.add(0, 1, 0, "歌曲").setIcon(android.R.drawable.ic_media_play)
            menu.add(0, 2, 1, "編輯").setIcon(android.R.drawable.ic_menu_edit)
            menu.add(0, 3, 2, "設定").setIcon(android.R.drawable.ic_menu_preferences)
            labelVisibilityMode = NavigationBarView.LABEL_VISIBILITY_SELECTED
            itemPaddingTop = dp(4); itemPaddingBottom = dp(4)
            minimumHeight = dp(56)
            setOnItemSelectedListener { item -> showPage(item.itemId - 1); true }
        }

        val content = android.widget.FrameLayout(this).apply {
            addView(songsPage); addView(editScroll); addView(settingsScroll)
        }
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(24), 0, 0)
            addView(toolbar); addView(status)
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(navBar)
        }
        setContentView(outer)
        showPage(0)

        // 系統返回手勢/鍵：先回歌曲頁
        onBackPressedDispatcher.addCallback(this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (currentPage != 0) showPage(0)
                    else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            })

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
            MaterialAlertDialogBuilder(this)
                .setTitle("封面")
                .setItems(arrayOf("從相簿選圖", "多源搜尋封面", "移除封面")) { _, which ->
                    when (which) {
                        0 -> startActivityForResult(
                            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                type = "image/*"
                                addCategory(Intent.CATEGORY_OPENABLE)
                            }, 3)
                        1 -> searchAll()
                        2 -> { coverBytes = null; coverView.setImageBitmap(null) }
                    }
                }.show()
        }
        saveBtn.setOnClickListener { saveTags() }

        if (!hasAudioPermission() && !audioPermAsked()) requestAudioPermission()
        else if (hasAudioPermission() && prefOn("auto_scan")) scanLocalSongs()
        checkUpdate(silent = true)
    }

    private fun applyThemeMode() {
        val mode = getSharedPreferences("musictag", MODE_PRIVATE)
            .getString("theme_mode", "跟系統")
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(when (mode) {
            "深色" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
            "淺色" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
            else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
    }


    private fun currentRun(): Int =
        packageManager.getPackageInfo(packageName, 0).versionName
            ?.substringAfterLast('.')?.toIntOrNull() ?: 0

    private fun checkUpdate(silent: Boolean = false) {
        CoroutineScope(Dispatchers.Main).launch {
            val latest = withContext(Dispatchers.IO) {
                runCatching {
                    val arr = JSONObject(get(
                        "https://api.github.com/repos/Clarestelle/MusicTag/actions/runs" +
                        "?per_page=10")).optJSONArray("workflow_runs")
                    var best = 0; var url = ""
                    if (arr != null) for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.optString("name") == "Build MusicTag" &&
                            o.optString("conclusion") == "success" &&
                            o.optInt("run_number") > best) {
                            best = o.optInt("run_number"); url = o.optString("html_url")
                        }
                    }
                    best to url
                }.getOrDefault(0 to "")
            }
            if (latest.first > currentRun() && latest.second.isNotEmpty()) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("有新版本 1.0.${latest.first}")
                    .setMessage("目前 1.0.${currentRun()}，要去下載嗎？")
                    .setPositiveButton("下載") { _, _ ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latest.second)))
                    }
                    .setNegativeButton("稍後", null).show()
            } else if (!silent) {
                status.text = "已是最新版 1.0.${currentRun()}"
            }
        }
    }

    private fun showChangelog() {
        CoroutineScope(Dispatchers.Main).launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    val arr = JSONArray(get(
                        "https://api.github.com/repos/Clarestelle/MusicTag/commits?per_page=15"))
                    val sb = StringBuilder()
                    for (i in 0 until arr.length()) {
                        val msg = arr.getJSONObject(i).optJSONObject("commit")
                            ?.optString("message")?.lineSequence()?.firstOrNull() ?: ""
                        if (msg.isNotEmpty()) sb.append("• ").append(msg).append("\n")
                    }
                    sb.toString()
                }.getOrDefault("讀不到更新日誌")
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("更新日誌")
                .setMessage(text.ifEmpty { "讀不到更新日誌" })
                .setPositiveButton("好", null).show()
        }
    }


    // 記憶體內只載入一次；批次時每首歌都查/寫，原本每次都整份重讀重寫（O(n²)，
    // 且並行時 read-modify-write 會互相覆蓋掉紀錄）
    private val historySet: MutableSet<String> by lazy {
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
            addAll(getSharedPreferences("musictag", MODE_PRIVATE)
                .getStringSet("match_history", emptySet()) ?: emptySet())
        }
    }
    private val historyLock = Any()

    private fun matchHistory(): MutableSet<String> = historySet

    private fun recordMatch(key: String) {
        historySet.add(key)
        synchronized(historyLock) {
            getSharedPreferences("musictag", MODE_PRIVATE).edit()
                .putStringSet("match_history", HashSet(historySet)).apply()
        }
    }

    private fun clearMatchHistory() {
        historySet.clear()
        getSharedPreferences("musictag", MODE_PRIVATE).edit()
            .remove("match_history").apply()
    }

    private fun prefOn(key: String): Boolean =
        getSharedPreferences("musictag", MODE_PRIVATE).getBoolean(key, true)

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
        status.text = "先允許讀取音樂權限 允許後會自動掃描"
        ActivityCompat.requestPermissions(this, arrayOf(audioPermission()), 2)
    }

    /** 已被永久拒絕（系統不再跳窗）時，帶使用者去 App 設定頁手動開 */
    private fun openAppSettings() {
        status.text = "權限被關閉了 在設定頁開啟「音樂和音訊」後回來再掃描"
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
            status.text = "沒有音樂權限掃不到歌 再按一次掃描，我帶你去設定頁開啟"
        } else {
            status.text = "沒有音樂權限掃不到歌 按掃描可以再授權一次"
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
                        MediaStore.Audio.Media.DISPLAY_NAME,
                        MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
                        MediaStore.Audio.Media.DATA),
                    "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} > ${getSharedPreferences("musictag", MODE_PRIVATE).getInt("min_sec", 30) * 1000}", null,
                    when (getSharedPreferences("musictag", MODE_PRIVATE).getString("sort_by", "歌名")) {
                        "歌手" -> "${MediaStore.Audio.Media.ARTIST} ASC"
                        "專輯" -> "${MediaStore.Audio.Media.ALBUM} ASC"
                        else -> "${MediaStore.Audio.Media.TITLE} ASC" }
                )?.use { c ->
                    while (c.moveToNext()) {  // 不設上限，掃全部
                        list.add(Song(c.getLong(0), c.getString(1) ?: "",
                            c.getString(2) ?: "", c.getString(3) ?: "",
                            c.getString(4) ?: "", c.getLong(5), c.getLong(6), c.getString(7) ?: ""))
                    }
                }
                list
            }
            localSongs = songs
            if (songs.isEmpty()) { status.text = "沒掃到歌曲"; songAdapter.submit(emptyList()); return@launch }
            status.text = "${songs.size} 首"
            songAdapter.submit(songs)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 4) {  // 系統寫入授權（單首寫回）
            val uri = pendingWriteUri; pendingWriteUri = null
            if (resultCode == Activity.RESULT_OK && uri != null) retryWriteBack(uri)
            else status.text = "沒有寫入授權，原檔未改動 標籤只留在快取副本"
            return
        }
        if (requestCode == 5) {  // 系統寫入授權（批次）
            val go = pendingBatchAfterConsent; pendingBatchAfterConsent = false
            if (resultCode == Activity.RESULT_OK && go) runBatchTag()
            else status.text = "沒有寫入授權，批次未執行 "
            return
        }
        if (requestCode == 3 && resultCode == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                contentResolver.openInputStream(uri)?.use { showCover(it.readBytes()) }
                status.text = "封面已換 按寫回生效"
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
            } ?: run { status.text = "讀不到這個檔案 "; return }
        } catch (e: Exception) {
            status.text = "讀取失敗：${e.message}"; return
        }
        pickedFile = tmp
        pickedName = name.substringBeforeLast('.')
        try {
            val tag = AudioFileIO.read(tmp).tag
            val base = name.substringBeforeLast('.')
            if (base.contains(" - ")) {
                val parts = base.split(" - ", limit = 2)
                artistIn.setText(parts[0].trim()); titleIn.setText(parts[1].trim())
            } else {
                titleIn.setText(tag?.getFirst(FieldKey.TITLE)?.ifEmpty { null } ?: base)
                artistIn.setText(tag?.getFirst(FieldKey.ARTIST) ?: "")
            }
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

    private fun get(url: String): String {
        val b = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) MusicTag/1.0")
        if (url.contains("music.163.com")) b.header("Referer", "https://music.163.com")
        if (url.contains("kuwo.cn")) b.header("Referer", "https://www.kuwo.cn")
        return client.newCall(b.build()).execute().use { it.body?.string() ?: "" }
    }

    private fun searchAll() {
        val title = titleIn.text.toString().trim()
        val artist = artistIn.text.toString().trim()
        if (title.isEmpty()) { status.text = "先填歌名 "; return }
        status.text = "多源搜尋中… "
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val r = withContext(Dispatchers.IO) { fetchSources(title, artist, force = true) }
                if (r.title.isNotEmpty()) titleIn.setText(r.title)
                if (r.artist.isNotEmpty()) artistIn.setText(r.artist)
                if (r.album.isNotEmpty()) albumIn.setText(r.album)
                if (r.year.isNotEmpty()) yearIn.setText(r.year)
                if (r.genre.isNotEmpty()) genreIn.setText(r.genre)
                if (r.track.isNotEmpty()) trackIn.setText(r.track)
                if (r.lyrics.isNotEmpty()) lyricsIn.setText(r.lyrics)
                r.cover?.let { showCover(it) }
                showCandidates(title, artist)
                status.text = if (r.sources.isEmpty()) "沒搜到結果 換個歌名試試"
                    else "搜尋完成 來源：${r.sources.joinToString("、")}（下方可換候選）"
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
                    val all = mutableListOf<JSONObject>()
                    for (cc in linkedSetOf("TW", ipCountry(), "US")) {
                        runCatching {
                            val arr = JSONObject(get(
                                "https://itunes.apple.com/search?term=$q&media=music" +
                                "&limit=10&country=$cc" +
                                if (cc == "TW") "&lang=zh_tw" else ""))
                                .getJSONArray("results")
                            for (i in 0 until arr.length()) all.add(arr.getJSONObject(i))
                        }
                    }
                    all.distinctBy { it.optString("trackName") + it.optString("artistName") +
                        it.optString("collectionName") }
                        .filter { acceptMatch(title, artist, it.optString("trackName"),
                            it.optString("artistName")) }
                        .sortedByDescending { matchScore(title, artist,
                            it.optString("trackName"), it.optString("artistName")) }
                        .take(5)
                }.getOrDefault(emptyList())
            }
            candidateList.removeAllViews()
            for (o in items) {
                candidateList.addView(TextView(this@MainActivity).apply {
                    text = "${o.optString("trackName")} — ${o.optString("artistName")}《${o.optString("collectionName")}》"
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
                        status.text = "已套用候選"
                    }
                })
            }
        }
    }

    /** 批次補標籤：先一次要齊全部歌曲的寫入授權（Android 11+ 規定），再逐首搜尋寫回 */
    private fun batchTag() {
        if (localSongs.isEmpty()) { status.text = "先掃描本機音樂 "; return }
        if (Build.VERSION.SDK_INT >= 30) {
            val uris = localSongs.map { song -> ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id) }
            pendingBatchAfterConsent = true
            status.text = "先允許寫入這些歌曲，批次才改得了標籤 "
            runCatching {
                startIntentSenderForResult(
                    MediaStore.createWriteRequest(contentResolver, uris).intentSender,
                    5, null, 0, 0, 0)
            }.onFailure { pendingBatchAfterConsent = false; runBatchTag() }
            return
        }
        runBatchTag()
    }

    private fun parallelism(): Int =
        getSharedPreferences("musictag", MODE_PRIVATE).getInt("parallel", 6).coerceIn(1, 16)

    private fun isTagComplete(tag: org.jaudiotagger.tag.Tag): Boolean =
        tag.getFirst(FieldKey.TITLE).isNotEmpty() &&
            tag.getFirst(FieldKey.ARTIST).isNotEmpty() &&
            tag.getFirst(FieldKey.ALBUM).isNotEmpty() &&
            tag.firstArtwork != null

    /** 單首補標籤；成功（含「本來就完整」「已匹配過」）回 true */
    private fun tagOne(song: Song): Boolean {
        val uri = ContentUris.withAppendedId(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
        // 副檔名要用真的：jaudiotagger 依副檔名挑解析器，原本一律 .mp3 會讓 m4a/flac 讀寫錯誤
        val ext = song.fileName.substringAfterLast('.', "").ifEmpty { "mp3" }
        val tmp = File(cacheDir, "batch-${song.id}.$ext")
        return try {
            if (song.fileName in matchHistory()) return true
            // 先唯讀直接檢查原檔：標籤已完整的歌（通常佔大多數）不必複製整首歌進快取
            if (song.path.isNotEmpty()) {
                val direct = File(song.path)
                if (direct.canRead()) {
                    val t = runCatching { AudioFileIO.read(direct).tag }.getOrNull()
                    if (t != null && isTagComplete(t)) return true
                }
            }
            contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: return false
            val audio = AudioFileIO.read(tmp)
            val tag = audio.tagOrCreateAndSetDefault
            if (isTagComplete(tag)) return true
            val r = fetchSources(song.fileName.substringBeforeLast('.'), "")
            if (r.sources.isEmpty()) return false
            if (r.title.isNotEmpty()) tag.setField(FieldKey.TITLE, r.title)
            if (r.artist.isNotEmpty()) tag.setField(FieldKey.ARTIST, r.artist)
            if (r.album.isNotEmpty()) tag.setField(FieldKey.ALBUM, r.album)
            if (r.year.isNotEmpty()) tag.setField(FieldKey.YEAR, r.year)
            if (r.genre.isNotEmpty()) tag.setField(FieldKey.GENRE, r.genre)
            r.cover?.let { bytes ->
                val img = File(cacheDir, "cover-${song.id}.jpg").apply { writeBytes(bytes) }
                try {
                    tag.deleteArtworkField()
                    tag.setField(ArtworkFactory.createArtworkFromFile(img))
                } finally { img.delete() }
            }
            audio.commit()
            contentResolver.openOutputStream(uri, "wt")?.use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            } ?: return false
            recordMatch(song.fileName)
            if (r.lyrics.isNotEmpty())
                saveLyricsLrc(song.fileName.substringBeforeLast('.')
                    .ifEmpty { song.title.ifEmpty { r.title } }, r.lyrics, song.path)
            true
        } catch (e: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }

    private fun runBatchTag() {
        val total = localSongs.size
        status.text = "批次補標籤中… 共 $total 首 "
        CoroutineScope(Dispatchers.Main).launch {
            // 先把 IP 所在國查好，避免第一批歌同時各打一次 ipapi
            if (prefOn("src_itunes")) withContext(Dispatchers.IO) { ipCountry() }
            // 滑動視窗並發：任何一首完成就立刻補上下一首，不再 6 首一組互相等最慢的那首
            val gate = kotlinx.coroutines.sync.Semaphore(parallelism())
            val done = java.util.concurrent.atomic.AtomicInteger()
            val okCount = java.util.concurrent.atomic.AtomicInteger()
            coroutineScope {
                localSongs.map { song ->
                    async(Dispatchers.IO) {
                        val ok = gate.withPermit { tagOne(song) }
                        if (ok) okCount.incrementAndGet()
                        val d = done.incrementAndGet()
                        if (d % 3 == 0 || d == total) withContext(Dispatchers.Main) {
                            status.text = "批次補標籤中… $d/$total（成功 ${okCount.get()}）"
                        }
                    }
                }.awaitAll()
            }
            status.text = "批次完成 成功 ${okCount.get()}/$total，歌詞在 Download/${lyricsDir()} "
        }
    }

    /** 批次匹配歌詞：只存同名 .lrc，不改標籤 */
    private fun batchLyrics() {
        if (localSongs.isEmpty()) { status.text = "先掃描本機音樂 "; return }
        status.text = "批次匹配歌詞中… 共 ${localSongs.size} 首 "
        CoroutineScope(Dispatchers.Main).launch {
            val existing = withContext(Dispatchers.IO) { existingLyricsNames() }
            // 同檔名（不同資料夾的同名歌）只存一份 .lrc，先合併避免數量對不上
            val unique = localSongs.distinctBy {
                it.fileName.substringBeforeLast('.').ifEmpty { it.title } }
            val merged = localSongs.size - unique.size
            val total = unique.size
            val gate = kotlinx.coroutines.sync.Semaphore(parallelism())
            val done = java.util.concurrent.atomic.AtomicInteger()
            val added = java.util.concurrent.atomic.AtomicInteger()
            val skipped = java.util.concurrent.atomic.AtomicInteger()
            val failed = java.util.concurrent.atomic.AtomicInteger()
            coroutineScope {
                unique.map { song ->
                    async(Dispatchers.IO) {
                        val code = gate.withPermit {
                            runCatching {
                                val base = song.fileName.substringBeforeLast('.')
                                    .ifEmpty { song.title }
                                if (base in existing || song.fileName in matchHistory()) return@runCatching 2
                                val lyrics = lyricsWithHeader(song.title, song.artist, song.album,
                                    fetchLyrics(song.fileName.substringBeforeLast('.'), ""))
                                if (lyrics.isEmpty()) 0
                                else if (saveLyricsLrc(base, lyrics, song.path) != null) { recordMatch(song.fileName); 1 } else 0
                            }.getOrDefault(0)
                        }
                        when (code) { 1 -> added; 2 -> skipped; else -> failed }.incrementAndGet()
                        val d = done.incrementAndGet()
                        if (d % 3 == 0 || d == total) withContext(Dispatchers.Main) {
                            status.text = "批次匹配歌詞中… $d/$total（新增 ${added.get()}、已有 ${skipped.get()}）"
                        }
                    }
                }.awaitAll()
            }
            status.text = "歌詞批次完成 新增 ${added.get()}、已有跳過 ${skipped.get()}、" +
                "沒找到 ${failed.get()}" + (if (merged > 0) "、同名合併 $merged" else "") +
                "，在 Download/${lyricsDir()} "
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
    private fun fetchLyrics(rawTitle: String, rawArtist: String): String {
        var title = rawTitle; var artist = rawArtist
        if (artist.isEmpty() && title.contains(" - ")) {
            val parts = title.split(" - ", limit = 2)
            artist = parts[0].trim(); title = parts[1].trim()
        }
        var lyrics = ""
        runCatching {
            val t = URLEncoder.encode(title, "UTF-8")
            val a = URLEncoder.encode(artist, "UTF-8")
            val arr = JSONArray(get("https://lrclib.net/api/search?track_name=$t&artist_name=$a"))
            var best: JSONObject? = null; var bestScore = 0.45
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val sc = matchScore(title, artist, o.optString("trackName"),
                    o.optString("artistName"))
                if (sc >= bestScore) { bestScore = sc; best = o }
            }
            if (best != null) {
                lyrics = toTrad(best.optString("syncedLyrics")
                    .ifEmpty { best.optString("plainLyrics") })
            }
        }
        if (lyrics.isEmpty()) runCatching {
            // Musixmatch（免費桌面介面，同步歌詞）
            val tok = JSONObject(get("https://apic-desktop.musixmatch.com/ws/1.1/" +
                "token.get?app_id=web-desktop-app-v1.0"))
                .getJSONObject("message").getJSONObject("body").optString("user_token")
            val q = URLEncoder.encode("$title $artist", "UTF-8")
            val search = JSONObject(get("https://apic-desktop.musixmatch.com/ws/1.1/" +
                "track.search?q=$q&page_size=5&app_id=web-desktop-app-v1.0&usertoken=$tok"))
            val tracks = search.getJSONObject("message").getJSONObject("body")
                .getJSONArray("track_list")
            if (tracks.length() > 0) {
                val track = tracks.getJSONObject(0).getJSONObject("track")
                if (acceptMatch(title, artist, track.optString("track_name"),
                        track.optString("artist_name"))) {
                    val sub = JSONObject(get("https://apic-desktop.musixmatch.com/ws/1.1/" +
                        "track.subtitle.get?track_id=${track.optLong("track_id")}" +
                        "&subtitle_format=lrc&app_id=web-desktop-app-v1.0&usertoken=$tok"))
                    lyrics = toTrad(sub.getJSONObject("message").getJSONObject("body")
                        .getJSONObject("subtitle").optString("subtitle_body"))
                }
            }
        }
        if (lyrics.isEmpty()) runCatching {
            // Megalobiz（免費 LRC 站）
            val q = URLEncoder.encode("$title $artist", "UTF-8")
            val html = get("https://www.megalobiz.com/search/all?qry=$q")
            val link = Regex("href=\"(/lrc/maker/[^\"]+)\"").find(html)?.groupValues?.get(1)
            if (link != null) {
                val page = get("https://www.megalobiz.com$link")
                val body = Regex("\\[\\d{2}:\\d{2}[^<]+").findAll(page)
                    .joinToString("\n") { it.value.trim() }
                if (body.isNotEmpty()) lyrics = toTrad(body)
            }
        }
        if (lyrics.isEmpty()) runCatching {
            // 網易雲（簡體自動轉繁體）
            val q = URLEncoder.encode("$title $artist", "UTF-8")
            val songs = JSONObject(get(
                "https://music.163.com/api/cloudsearch/pc?s=$q&type=1&limit=5"))
                .optJSONObject("result")?.optJSONArray("songs")
            var bestId = 0L; var bestScore = 0.45
            if (songs != null) for (i in 0 until songs.length()) {
                val o = songs.getJSONObject(i)
                val ar = o.optJSONArray("ar")?.optJSONObject(0)?.optString("name") ?: ""
                val sc = matchScore(title, artist, o.optString("name"), ar)
                if (sc >= bestScore) { bestScore = sc; bestId = o.optLong("id") }
            }
            if (bestId > 0) {
                val lrc = JSONObject(get(
                    "https://music.163.com/api/song/lyric?id=$bestId&lv=1&kv=1&tv=-1"))
                    .optJSONObject("lrc")?.optString("lyric") ?: ""
                if (lrc.isNotEmpty()) lyrics = toTrad(lrc)
            }
        }
        if (lyrics.isEmpty()) runCatching {
            // 酷我（簡體自動轉繁體）
            val q = URLEncoder.encode("$title $artist", "UTF-8")
            val text = get("https://search.kuwo.cn/r.s?all=$q&ft=music" +
                "&itemset=web_2013&client=kt&pn=0&rn=5&rformat=json&encoding=utf8")
                .replace("'", "\"")
            val list = JSONObject(text).optJSONArray("abslist")
            var bestId = ""; var bestScore = 0.45
            if (list != null) for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val sc = matchScore(title, artist, o.optString("SONGNAME"),
                    o.optString("ARTIST"))
                if (sc >= bestScore) {
                    bestScore = sc; bestId = o.optString("DC_TARGETID")
                }
            }
            if (bestId.isNotEmpty()) {
                val data = JSONObject(get(
                    "https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=$bestId"))
                    .optJSONObject("data")?.optJSONArray("lrclist")
                if (data != null && data.length() > 0) {
                    val sb = StringBuilder()
                    for (i in 0 until data.length()) {
                        val o = data.getJSONObject(i)
                        val sec = o.optString("time").toDoubleOrNull() ?: 0.0
                        val mm = (sec / 60).toInt(); val ss = sec % 60
                        sb.append(String.format("[%02d:%05.2f]%s\n", mm, ss,
                            o.optString("lineLyric")))
                    }
                    lyrics = toTrad(sb.toString())
                }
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
                    val album: String, val fileName: String,
                    val albumId: Long = 0, val durationMs: Long = 0, val path: String = "")

    private fun lyricsDir(): String =
        getSharedPreferences("musictag", MODE_PRIVATE)
            .getString("lyrics_dir", "MusicTagLyrics")?.trim()
            ?.ifEmpty { "MusicTagLyrics" } ?: "MusicTagLyrics"

    data class Result(var title: String = "", var artist: String = "", var album: String = "",
                      var year: String = "", var genre: String = "", var track: String = "",
                      var lyrics: String = "", var cover: ByteArray? = null,
                      val sources: MutableList<String> = mutableListOf())

   
private fun normName(x: String): String =
java.text.Normalizer.normalize(x.lowercase(), java.text.Normalizer.Form.NFD)
.replace(Regex("\\p{Mn}+"), "")
.replace(Regex("\\(feat\\.[^)]*\\)"), "")
.replace(Regex("[\\s\\-_/·・《》〈〉()（）\\[\\]'\".,，。:：!！?？]"), "")

/** 候選與原歌名/歌手相似度 0~1，中文歌不接受無關外文結果 */
private fun matchScore(title: String, artist: String,
candTitle: String, candArtist: String): Double {
val t = normName(title); val ct = normName(candTitle)
val a = normName(artist); val ca = normName(candArtist)
if (t.isEmpty() || ct.isEmpty()) return 0.0
var score = when {
t == ct -> 0.7
ct.contains(t) || t.contains(ct) -> 0.55
else -> {
val common = t.toSet().intersect(ct.toSet()).size
0.5 * common.toDouble() / maxOf(t.toSet().size, ct.toSet().size)
}
}
if (a.isNotEmpty() && ca.isNotEmpty()) {
if (a == ca || ca.contains(a) || a.contains(ca)) score += 0.3
else {
val common = a.toSet().intersect(ca.toSet()).size
score += 0.15 * common.toDouble() / maxOf(a.toSet().size, ca.toSet().size)
}
} else score += 0.1
val titleChinese = title.any { it.code in 0x4E00..0x9FFF}
val candChinese = (candTitle + candArtist).any { it.code in 0x4E00..0x9FFF}
if (titleChinese && !candChinese) return 0.0
val artistChinese = artist.any { it.code in 0x4E00..0x9FFF }
// 中英混合：歌名完全吻合時，歌手名中英寫法不同不扣分
if (artistChinese && ca.isNotEmpty() && t != ct &&
    !candArtist.any { it.code in 0x4E00..0x9FFF }) score -= 0.3
return score
}

private fun acceptMatch(title: String, artist: String,
candTitle: String, candArtist: String): Boolean =
matchScore(title, artist, candTitle, candArtist) >= if (prefOn("strict_match")) 0.45 else 0.2

     @Volatile private var detectedCountry: String? = null
    private fun ipCountry(): String {
        detectedCountry?.let { return it }
        val c = runCatching {
            JSONObject(get("https://ipapi.co/json/")).optString("country_code")
        }.getOrDefault("")
        detectedCountry = c.ifEmpty { "TW" }
        return detectedCountry!!
    }

    /** 單一來源的查詢結果；各來源平行查完後，依固定優先順序合併（與原本依序填入的結果一致） */
    private class Part(var title: String = "", var artist: String = "", var album: String = "",
                       var year: String = "", var genre: String = "", var track: String = "",
                       var coverUrl: String = "", var source: String = "")

    private fun <T> bg(block: () -> T): java.util.concurrent.CompletableFuture<T> =
        java.util.concurrent.CompletableFuture.supplyAsync({ block() }, ioPool)

    private fun fetchCover(url: String): ByteArray? = runCatching {
        client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.bytes() }
    }.getOrNull()

    private fun <T> java.util.concurrent.CompletableFuture<T>.await(sec: Long = 30): T? =
        runCatching { get(sec, TimeUnit.SECONDS) }.getOrNull()

    private fun fetchSources(rawTitle: String, rawArtist: String, force: Boolean = false): Result {
        var title0 = rawTitle; var artist0 = rawArtist
        if (artist0.isEmpty() && title0.contains(" - ")) {
            val parts = title0.split(" - ", limit = 2)
            artist0 = parts[0].trim(); title0 = parts[1].trim()
        }
        val title = title0; val artist = artist0
        if (force) fetchCache.remove("$title|$artist")
        fetchCache["$title|$artist"]?.let { return it }
        val r = Result()
        val lyricsFuture = bg { fetchLyrics(title, artist) }
        val q = URLEncoder.encode("$title $artist", "UTF-8")

        // ── 第一層：主要來源全部同時查 ──────────────────────────────
        val itunesF = if (prefOn("src_itunes")) bg {
            runCatching {
                // 台灣源保繁中＋IP 所在國＋美國全球源，三邊候選一起評分（三個國家同時查）
                val countries = linkedSetOf("TW", ipCountry(), "US")
                val calls = countries.map { cc -> cc to bg {
                    runCatching {
                        JSONObject(get("https://itunes.apple.com/search?term=$q&media=music" +
                            "&limit=10&country=$cc" + if (cc == "TW") "&lang=zh_tw" else ""))
                            .getJSONArray("results")
                    }.getOrNull()
                } }
                var best: JSONObject? = null; var bestScore = 0.45; var bestCountry = ""
                for ((cc, f) in calls) {
                    val arr = f.await() ?: continue
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val sc = matchScore(title, artist, o.optString("trackName"),
                            o.optString("artistName")) + if (cc == "TW") 0.03 else 0.0
                        if (sc >= bestScore) { bestScore = sc; best = o; bestCountry = cc }
                    }
                }
                best?.let { o ->
                    Part(title = o.optString("trackName"), artist = o.optString("artistName"),
                        album = o.optString("collectionName"),
                        year = o.optString("releaseDate").take(4),
                        genre = o.optString("primaryGenreName"),
                        track = o.optInt("trackNumber", 0).let { if (it > 0) it.toString() else "" },
                        coverUrl = o.optString("artworkUrl100").replace("100x100", "600x600"),
                        source = "iTunes $bestCountry")
                }
            }.getOrNull()
        } else null

        val deezerF = if (prefOn("src_deezer")) bg {
            runCatching {
                val arr = JSONObject(get("https://api.deezer.com/search?q=$q&limit=10"))
                    .getJSONArray("data")
                var best: JSONObject? = null; var bestScore = 0.45
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val sc = matchScore(title, artist, o.optString("title"),
                        o.getJSONObject("artist").optString("name"))
                    if (sc >= bestScore) { bestScore = sc; best = o }
                }
                best?.let { o ->
                    val alb = o.getJSONObject("album")
                    Part(title = o.optString("title"),
                        artist = o.getJSONObject("artist").optString("name"),
                        album = alb.optString("title"),
                        coverUrl = alb.optString("cover_big"), source = "Deezer")
                }
            }.getOrNull()
        } else null

        val neteaseF = if (prefOn("src_netease")) bg {
            runCatching {
                val songs = JSONObject(get(
                    "https://music.163.com/api/cloudsearch/pc?s=$q&type=1&limit=5"))
                    .optJSONObject("result")?.optJSONArray("songs")
                var best: JSONObject? = null; var bestScore = 0.45
                if (songs != null) for (i in 0 until songs.length()) {
                    val o = songs.getJSONObject(i)
                    val ar = o.optJSONArray("ar")?.optJSONObject(0)?.optString("name") ?: ""
                    val sc = matchScore(title, artist, o.optString("name"), ar)
                    if (sc >= bestScore) { bestScore = sc; best = o }
                }
                best?.let { b ->
                    val ar = b.optJSONArray("ar")?.optJSONObject(0)?.optString("name") ?: ""
                    val al = b.optJSONObject("al")
                    Part(title = toTrad(b.optString("name")), artist = toTrad(ar),
                        album = toTrad(al?.optString("name") ?: ""),
                        coverUrl = al?.optString("picUrl") ?: "", source = "網易雲")
                }
            }.getOrNull()
        } else null

        val kuwoF = if (prefOn("src_kuwo")) bg {
            runCatching {
                val text = get("https://search.kuwo.cn/r.s?all=$q&ft=music" +
                    "&itemset=web_2013&client=kt&pn=0&rn=5&rformat=json&encoding=utf8")
                    .replace("'", "\"")
                val list = JSONObject(text).optJSONArray("abslist")
                var best: JSONObject? = null; var bestScore = 0.45
                if (list != null) for (i in 0 until list.length()) {
                    val o = list.getJSONObject(i)
                    val sc = matchScore(title, artist, o.optString("NAME"),
                        o.optString("ARTIST").replace("&nbsp;", " "))
                    if (sc >= bestScore) { bestScore = sc; best = o }
                }
                best?.let { b ->
                    Part(title = toTrad(b.optString("NAME")),
                        artist = toTrad(b.optString("ARTIST").replace("&nbsp;", " ")),
                        album = toTrad(b.optString("ALBUM")), source = "酷我")
                }
            }.getOrNull()
        } else null

        // 依優先順序把一個來源填進 r（只補空欄位）
        var coverUrl = ""
        fun merge(p: Part?) {
            if (p == null) return
            if (r.title.isEmpty()) r.title = p.title
            if (r.artist.isEmpty()) r.artist = p.artist
            if (r.album.isEmpty()) r.album = p.album
            if (r.year.isEmpty()) r.year = p.year
            if (r.genre.isEmpty()) r.genre = p.genre
            if (r.track.isEmpty()) r.track = p.track
            if (coverUrl.isEmpty()) coverUrl = p.coverUrl
            r.sources.add(p.source)
        }
        merge(itunesF?.await())
        merge(deezerF?.await())
        merge(neteaseF?.await())
        merge(kuwoF?.await())

        // ── 第二層：備援來源，主要來源已經湊齊就完全不打（省掉兩個很重的網頁抓取）──
        // 封面有網址了就先開始下載，和備援查詢重疊
        val earlyCover = coverUrl
        var coverF = if (earlyCover.isNotEmpty()) bg { fetchCover(earlyCover) } else null
        val spotifyF = if (prefOn("src_spotify") && (r.title.isEmpty() || coverUrl.isEmpty())) bg {
            runCatching {
                val html = get("https://open.spotify.com/search/" +
                    URLEncoder.encode("$title $artist", "UTF-8") + "/tracks")
                val name = Regex("\"name\":\"([^\"]+)\",\"type\":\"track\"")
                    .find(html)?.groupValues?.get(1)
                val img = Regex("https://i\\.scdn\\.co/image/[a-z0-9]+").find(html)?.value
                if (name != null && acceptMatch(title, artist, name, artist))
                    Part(title = name, coverUrl = img ?: "", source = "Spotify")
                else null
            }.getOrNull()
        } else null
        val youtubeF = if (prefOn("src_youtube") && r.title.isEmpty()) bg {
            runCatching {
                val html = get("https://music.youtube.com/search?q=" +
                    URLEncoder.encode("$title $artist", "UTF-8"))
                val ct = Regex("\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\"")
                    .find(html)?.groupValues?.get(1)
                if (ct != null && acceptMatch(title, artist, ct, artist))
                    Part(title = ct, source = "YouTube Music")
                else null
            }.getOrNull()
        } else null
        // MusicBrainz 只會補空的歌名/專輯/年份，而且限速每秒 1 次，所以只在真的缺資料時才問
        val mbF = if (prefOn("src_musicbrainz") &&
            (r.title.isEmpty() || r.album.isEmpty() || r.year.isEmpty())) bg {
            runCatching {
                mbWait()
                val mq = URLEncoder.encode("recording:\"$title\" AND artist:\"$artist\"", "UTF-8")
                val arr = JSONObject(get(
                    "https://musicbrainz.org/ws/2/recording/?query=$mq&fmt=json&limit=1"))
                    .getJSONArray("recordings")
                if (arr.length() > 0) {
                    val o = arr.getJSONObject(0)
                    val rel = o.optJSONArray("releases")?.optJSONObject(0)
                    Part(title = o.optString("title"), album = rel?.optString("title") ?: "",
                        year = rel?.optString("date")?.take(4) ?: "", source = "MusicBrainz")
                } else null
            }.getOrNull()
        } else null
        merge(spotifyF?.await())
        merge(youtubeF?.await())
        merge(mbF?.await())

        if (coverF == null && coverUrl.isNotEmpty()) { val cu = coverUrl; coverF = bg { fetchCover(cu) } }
        r.cover = coverF?.await()
        r.lyrics = lyricsFuture.await(15) ?: ""
        if (r.lyrics.isNotEmpty() && prefOn("lyrics_header")) r.lyrics = lyricsWithHeader(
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
        val enFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { creditsFromWikiEn(title, artist) }.getOrNull() }
        listOf(wikiFuture, enFuture, mbFuture).forEach { f ->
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


    private fun creditsFromWikiEn(title: String, artist: String): Credits? {
        val c = Credits()
        val q = URLEncoder.encode("$title $artist song", "UTF-8")
        val arr = JSONObject(get(
            "https://en.wikipedia.org/w/api.php?action=query&list=search" +
            "&srsearch=$q&format=json&srlimit=3"))
            .optJSONObject("query")?.optJSONArray("search") ?: return null
        for (i in 0 until arr.length()) {
            val page = arr.optJSONObject(i)?.optString("title") ?: continue
            if (!page.lowercase().contains(title.lowercase().take(12))) continue
            val p = URLEncoder.encode(page, "UTF-8")
            val wt = JSONObject(get(
                "https://en.wikipedia.org/w/api.php?action=parse&page=$p" +
                "&prop=wikitext&format=json"))
                .optJSONObject("parse")?.optJSONObject("wikitext")?.optString("*") ?: ""
            fun field(vararg names: String): String {
                for (name in names) Regex("\\|\\s*$name\\s*=\\s*(.+)").find(wt)
                    ?.groupValues?.get(1)?.let { return cleanName(it) }
                return ""
            }
            c.lyricist = field("writer", "lyrics", "lyricist")
            c.composer = field("composer", "music")
            c.producer = field("producer")
            if (c.lyricist.isNotEmpty() || c.composer.isNotEmpty() ||
                c.producer.isNotEmpty()) break
        }
        return if (c.lyricist.isEmpty() && c.composer.isEmpty() &&
            c.producer.isEmpty()) null else c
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
        if (c.lyricist.isNotEmpty()) head.append("[00:00.01]作詞：${c.lyricist}\n")
        if (c.composer.isNotEmpty()) head.append("[00:00.02]作曲：${c.composer}\n")
        if (c.arranger.isNotEmpty()) head.append("[00:00.03]編曲：${c.arranger}\n")
        if (c.producer.isNotEmpty()) head.append("[00:00.04]製作人：${c.producer}\n")
        return head.toString() + lyrics
    }

    /**
     * 歌詞存本地 .lrc（Download/MusicTagLyrics/歌名.lrc），不寫入 mp3。
     * Android 10+ 直接寫 Download 路徑會被系統擋，改走 MediaStore Downloads，
     * 不需任何儲存權限；同名舊檔先刪再寫，保證是最新歌詞。
     */
    private fun saveLyricsLrc(rawName: String, text: String, songPath: String = ""): String? {
        val name = rawName.trim().ifEmpty { "lyrics" }
            .replace(Regex("[\\\\/:*?\"<>|]"), "_") + ".lrc"
        // 歌詞與歌曲同路徑
        if (songPath.isNotEmpty()) {
            val dir = File(songPath).parentFile
            if (dir != null) runCatching {
                val f = File(dir, name); f.writeText(text); return f.absolutePath
            }
            if (Build.VERSION.SDK_INT >= 29 && dir != null) runCatching {
                val rel = dir.absolutePath
                    .removePrefix("/storage/emulated/0/").trim('/') + "/"
                val uri = contentResolver.insert(
                    MediaStore.Files.getContentUri("external"), ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                    })
                if (uri != null) {
                    contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(text.toByteArray(Charsets.UTF_8)) }
                    return File(dir, name).absolutePath
                }
            }
        }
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
        val f = pickedFile ?: run { status.text = "先選一首歌 "; return }
        val uri = pickedUri
        status.text = "寫入中… "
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
                        val songPath = pickedUri?.let { u ->
                            runCatching {
                                contentResolver.query(u, arrayOf(MediaStore.Audio.Media.DATA),
                                    null, null, null)?.use { c ->
                                    if (c.moveToFirst()) c.getString(0) else null }
                            }.getOrNull()
                        } ?: ""
                        saveLyricsLrc(pickedName.ifEmpty { titleIn.text.toString() },
                            lyricsIn.text.toString(), songPath)
                    } else null
                status.text = (when {
                    wroteBack -> "標籤寫回原檔案完成 "
                    pendingWriteUri != null -> "等你按系統窗的「允許」，才寫得回原檔案 "
                    else -> "標籤只寫入快取副本，原檔未改動（來源唯讀）"
                }) + (if (lrcPath != null) "\n歌詞已存本地 .lrc：$lrcPath " else "")
            } catch (e: Exception) {
                status.text = "寫入失敗：${e.message}"
            }
        }
    }

    /** 系統寫入授權通過後，把已改好的快取副本寫回原檔案 */
    private fun retryWriteBack(uri: Uri) {
        val f = pickedFile ?: return
        status.text = "寫回原檔案中… "
        CoroutineScope(Dispatchers.Main).launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        f.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("provider 不給寫入")
                    true
                }.getOrDefault(false)
            }
            status.text = if (ok) "標籤寫回原檔案完成 💕"
                else "寫回還是失敗 原檔未改動，標籤只留在快取副本"
        }
    }
}
