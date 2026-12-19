package ltd.yooo.cursorwebchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class SettingsActivity : AppCompatActivity() {
    private lateinit var list: LinearLayout
    private lateinit var editor: EditText
    private lateinit var editButton: Button
    private lateinit var currentUrlPreview: TextView
    private var currentPageUrl: String? = null
    private var editing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)

        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

        val root = findViewById<LinearLayout>(R.id.settings_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, maxOf(sys.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        val toolbar = findViewById<Toolbar>(R.id.settings_toolbar)
        setSupportActionBar(toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        list = findViewById(R.id.origin_list)
        editor = findViewById(R.id.origin_editor)
        editButton = findViewById(R.id.origin_edit)
        editButton.setOnClickListener { onEditSave() }

        if (savedInstanceState?.getBoolean(STATE_EDITING) == true) {
            editing = true
            editor.setText(savedInstanceState.getString(STATE_DRAFT).orEmpty())
            showEditor()
        } else {
            showList()
        }

        findViewById<Button>(R.id.page_reload).setOnClickListener {
            MainActivityBridge.instance?.get()?.reloadPage()
            finish()
        }

        currentUrlPreview = findViewById(R.id.current_url_preview)
        findViewById<Button>(R.id.copy_current_url).setOnClickListener {
            copyCurrentPageUrl()
        }
        refreshCurrentUrl()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_EDITING, editing)
        outState.putString(STATE_DRAFT, editor.text.toString())
    }

    private fun onEditSave() {
        if (!editing) {
            editor.setText(AppSettings.originsText(this))
            editing = true
            showEditor()
            return
        }
        when (val result = AppSettings.saveOriginsText(this, editor.text.toString())) {
            SaveOriginsResult.Ok -> {
                Toast.makeText(this, R.string.origin_list_saved, Toast.LENGTH_SHORT).show()
                editing = false
                showList()
            }
            SaveOriginsResult.Switched -> {
                Toast.makeText(this, R.string.origin_saved, Toast.LENGTH_SHORT).show()
                finish()
            }
            SaveOriginsResult.Busy ->
                Toast.makeText(this, R.string.origin_save_busy, Toast.LENGTH_LONG).show()
            is SaveOriginsResult.Invalid ->
                Toast.makeText(this, getString(R.string.origin_bad_line, result.line), Toast.LENGTH_LONG).show()
            is SaveOriginsResult.Duplicate ->
                Toast.makeText(this, getString(R.string.origin_duplicate_line, result.url), Toast.LENGTH_LONG).show()
        }
    }

    private fun showList() {
        editor.visibility = View.GONE
        list.visibility = View.VISIBLE
        editButton.setText(R.string.origin_edit)
        renderList()
    }

    private fun showEditor() {
        list.visibility = View.GONE
        editor.visibility = View.VISIBLE
        editButton.setText(R.string.origin_save)
    }

    private fun renderList() {
        list.removeAllViews()
        val current = AppSettings.origin(this)
        for (row in AppSettings.originRows(this)) {
            when (row) {
                OriginRow.Gap -> list.addView(spacer(8))
                OriginRow.Rule -> list.addView(rule())
                is OriginRow.Server -> list.addView(serverRow(row, row.url == current))
            }
        }
    }

    private fun serverRow(row: OriginRow.Server, isCurrent: Boolean): View {
        val item = layoutInflater.inflate(R.layout.item_origin, list, false)
        val title = item.findViewById<TextView>(R.id.origin_label)
        val detail = item.findViewById<TextView>(R.id.origin_url)
        val mark = item.findViewById<TextView>(R.id.origin_current_mark)
        if (row.label.isNotEmpty()) {
            title.text = row.label
            detail.text = row.url
            detail.visibility = View.VISIBLE
        } else {
            title.text = row.url
            detail.visibility = View.GONE
        }
        mark.visibility = if (isCurrent) View.VISIBLE else View.GONE
        item.setOnClickListener { selectOrigin(row.url) }
        return item
    }

    private fun rule(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val px = dp(10)
            setPadding(0, px, 0, px)
        }
        wrap.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
            setBackgroundColor(0xFFD0D0CB.toInt())
        })
        return wrap
    }

    private fun spacer(heightDp: Int): View =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(heightDp),
            )
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun selectOrigin(url: String) {
        if (url == AppSettings.origin(this)) {
            MainActivityBridge.instance?.get()?.reloadPage()
            finish()
            return
        }
        when (AppSettings.setCurrent(this, url)) {
            SetCurrentResult.Ok -> {
                Toast.makeText(this, R.string.origin_saved, Toast.LENGTH_SHORT).show()
                finish()
            }
            SetCurrentResult.Busy ->
                Toast.makeText(this, R.string.origin_busy, Toast.LENGTH_LONG).show()
            SetCurrentResult.Invalid, SetCurrentResult.NotInList ->
                Toast.makeText(this, R.string.origin_invalid, Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshCurrentUrl() {
        val main = MainActivityBridge.instance?.get()
        updateCurrentUrlPreview(main?.currentPageUrlSnapshot())
        main?.readCurrentPageUrl { url ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateCurrentUrlPreview(url)
            }
        }
    }

    private fun updateCurrentUrlPreview(url: String?) {
        currentPageUrl = url
        if (url.isNullOrEmpty()) {
            currentUrlPreview.text = ""
            currentUrlPreview.visibility = View.GONE
        } else {
            currentUrlPreview.text = url
            currentUrlPreview.visibility = View.VISIBLE
        }
    }

    private fun copyCurrentPageUrl() {
        val main = MainActivityBridge.instance?.get()
        if (main == null) {
            writeUrlOrNotifyUnavailable(currentPageUrl)
            return
        }
        main.readCurrentPageUrl { url ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateCurrentUrlPreview(url)
                writeUrlOrNotifyUnavailable(url)
            }
        }
    }

    private fun writeUrlOrNotifyUnavailable(url: String?) {
        if (url.isNullOrEmpty()) {
            Toast.makeText(this, R.string.current_url_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("url", url))
        Toast.makeText(this, R.string.current_url_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val STATE_EDITING = "origin_editing"
        private const val STATE_DRAFT = "origin_draft"
    }
}
