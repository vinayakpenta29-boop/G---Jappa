package com.example.pricetagreader

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import com.github.chrisbanes.photoview.PhotoView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private var tempImageUri: Uri? = null
    private var serialIndex = 1

    private var displayedRowIndex = 0
    private var selectedRowId: Int? = null
    private val rowViewsByTagId = mutableMapOf<Int, TableRow>()

    private lateinit var tableLayout: TableLayout
    private lateinit var loadingOverlay: FrameLayout
    private lateinit var fabCamera: ExtendedFloatingActionButton
    private lateinit var cardFilterHint: MaterialCardView
    private lateinit var tvFilterHint: TextView
    private lateinit var tvClearFilterHint: TextView
    private lateinit var cardLastJappaSale: MaterialCardView
    private lateinit var btnToggleLastJappa: ImageView
    private lateinit var tvLastJappaDate: TextView
    private lateinit var tvLastJappaCaption: TextView

    private var totalJappaAmount = 0
    private var cutoffPercentage = 0.0
    private lateinit var switchCutOff: SwitchCompat
    private var totalTableRow: TableRow? = null

    private var isLastJappaCardEnabled = true
    private var lastJappaCardColor: Int = Color.parseColor("#EEF3FF")
    private var activeFilters = mutableMapOf<String, String>()
    private lateinit var database: AppDatabase

    private val PREFS_NAME = "PriceTagSettings"
    private val CUTOFF_PERCENT_KEY = "CutoffPercent"
    private val CUTOFF_SWITCH_KEY = "CutoffSwitch"
    private val LAST_JAPPA_VISIBLE_KEY = "LastJappaVisible"
    private val LAST_JAPPA_COLOR_KEY = "LastJappaCardColor"

    private val premiumPaletteColors = listOf(
        Color.parseColor("#EEF3FF"),
        Color.parseColor("#E8F5E9"),
        Color.parseColor("#FFF8E1"),
        Color.parseColor("#FCE4EC"),
        Color.parseColor("#EDE7F6"),
        Color.parseColor("#E0F7FA"),
        Color.parseColor("#1E293B"),
        Color.parseColor("#2E1065")
    )

    private var currentTagForSecondImage: PriceTag? = null

    private val galleryLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            showLoading()
            processImage(it, isFromCamera = false)
        }
    }

    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) {
            tempImageUri?.let { uri ->
                showLoading()
                processImage(uri, isFromCamera = true)
            }
        } else {
            hideLoading()
        }
    }

    private val secondImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let {
            val localPath = saveImageLocally(it)
            currentTagForSecondImage?.let { tag ->
                val updatedTag = tag.copy(secondImagePath = localPath)
                currentTagForSecondImage = updatedTag
                lifecycleScope.launch(Dispatchers.IO) {
                    database.priceTagDao().updateTag(updatedTag)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Second Image Added!", Toast.LENGTH_SHORT).show()
                        showOriginalImage(updatedTag)
                        refreshTable()
                    }
                }
            }
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchCamera()
        } else {
            Toast.makeText(this, "Camera permission is required to scan tags", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        setContentView(R.layout.activity_main)

        database = AppDatabase.getDatabase(this)

        tableLayout = findViewById(R.id.tableLayout)
        switchCutOff = findViewById(R.id.switchCutOff)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        fabCamera = findViewById(R.id.fabCamera)
        cardFilterHint = findViewById(R.id.cardFilterHint)
        tvFilterHint = findViewById(R.id.tvFilterHint)
        tvClearFilterHint = findViewById(R.id.tvClearFilterHint)
        cardLastJappaSale = findViewById(R.id.cardLastJappaSale)
        btnToggleLastJappa = findViewById(R.id.btnToggleLastJappa)
        tvLastJappaDate = findViewById(R.id.tvLastJappaDate)
        tvLastJappaCaption = findViewById(R.id.tvLastJappaCaption)

        btnToggleLastJappa.setOnClickListener {
            setLastJappaCardEnabled(!isLastJappaCardEnabled, showFeedback = true)
        }

        cardLastJappaSale.setOnLongClickListener {
            showLastJappaColorDialog()
            true
        }

        fabCamera.setOnClickListener {
            showImageOptions()
        }

        switchCutOff.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(CUTOFF_SWITCH_KEY, isChecked).apply()
            updateTableTotalRow()
        }

        tvClearFilterHint.setOnClickListener {
            activeFilters.clear()
            refreshTable()
        }

        loadSavedData()
    }

    private fun applyLastJappaCardTheme(bgColor: Int, persist: Boolean) {
        lastJappaCardColor = bgColor
        if (persist) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(LAST_JAPPA_COLOR_KEY, bgColor)
                .apply()
        }

        val isLightSurface = ColorUtils.calculateLuminance(bgColor) > 0.45

        val strokeColor = if (isLightSurface) {
            ColorUtils.blendARGB(bgColor, Color.BLACK, 0.22f)
        } else {
            ColorUtils.blendARGB(bgColor, Color.WHITE, 0.28f)
        }

        val primaryTextColor = if (isLightSurface) {
            Color.parseColor("#0F172A")
        } else {
            Color.parseColor("#F8FAFC")
        }

        val secondaryTextColor = if (isLightSurface) {
            Color.parseColor("#334155")
        } else {
            Color.parseColor("#CBD5E1")
        }

        cardLastJappaSale.setCardBackgroundColor(bgColor)
        cardLastJappaSale.strokeColor = strokeColor
        cardLastJappaSale.strokeWidth = dpToPx(1.5f)
        tvLastJappaDate.setTextColor(primaryTextColor)
        tvLastJappaCaption.setTextColor(secondaryTextColor)
    }

    private fun showLastJappaColorDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_jappa_card_color, null)
        val gridPalette = dialogView.findViewById<GridLayout>(R.id.gridColorPalette)

        var dialogRef: androidx.appcompat.app.AlertDialog? = null

        val swatchSize = dpToPx(46f)
        val swatchMargin = dpToPx(8f)

        premiumPaletteColors.forEach { swatchColor ->
            val circleView = View(this).apply {
                val isSelected = swatchColor == lastJappaCardColor
                val borderColor = if (isSelected) {
                    ContextCompat.getColor(this@MainActivity, R.color.primaryColor)
                } else {
                    if (ColorUtils.calculateLuminance(swatchColor) > 0.45) {
                        Color.parseColor("#94A3B8")
                    } else {
                        Color.parseColor("#475569")
                    }
                }

                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchColor)
                    setStroke(if (isSelected) dpToPx(3.5f) else dpToPx(1.5f), borderColor)
                }

                layoutParams = GridLayout.LayoutParams().apply {
                    width = swatchSize
                    height = swatchSize
                    setMargins(swatchMargin, swatchMargin, swatchMargin, swatchMargin)
                }

                isClickable = true
                isFocusable = true
                setOnClickListener {
                    applyLastJappaCardTheme(swatchColor, persist = true)
                    Toast.makeText(this@MainActivity, "Card color updated", Toast.LENGTH_SHORT).show()
                    dialogRef?.dismiss()
                }
            }
            gridPalette.addView(circleView)
        }

        dialogRef = MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setTitle("Last Jappa Card Color")
            .setView(dialogView)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun dpToPx(dp: Float): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun setLastJappaCardEnabled(enabled: Boolean, showFeedback: Boolean) {
        isLastJappaCardEnabled = enabled
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(LAST_JAPPA_VISIBLE_KEY, enabled)
            .apply()

        if (enabled) {
            cardLastJappaSale.visibility = View.VISIBLE
            btnToggleLastJappa.setImageResource(android.R.drawable.ic_menu_view)
            btnToggleLastJappa.alpha = 1.0f
            if (showFeedback) {
                Toast.makeText(this, "Last Jappa Sold card enabled", Toast.LENGTH_SHORT).show()
            }
        } else {
            cardLastJappaSale.visibility = View.GONE
            btnToggleLastJappa.setImageResource(android.R.drawable.ic_secure)
            btnToggleLastJappa.alpha = 0.65f
            if (showFeedback) {
                Toast.makeText(this, "Last Jappa Sold card hidden", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startOfDay(date: Date): Date {
        val cal = Calendar.getInstance().apply {
            time = date
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.time
    }

    private fun updateLastJappaSummary(tags: List<PriceTag>) {
        val formatter = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).apply {
            isLenient = false
        }

        val lastJappaTag = tags.lastOrNull { tag ->
            tag.jappa.isNotBlank() && tag.jappa != "-" && tag.date.isNotBlank() && tag.date != "-"
        }

        if (lastJappaTag == null) {
            tvLastJappaDate.text = "Last Jappa Sold: -"
            tvLastJappaCaption.text = "No Jappa sales recorded yet"
            return
        }

        val parsedLastDate = try {
            formatter.parse(lastJappaTag.date.trim())
        } catch (e: Exception) {
            null
        }

        tvLastJappaDate.text = "Last Jappa Sold: ${lastJappaTag.date}"

        if (parsedLastDate == null) {
            tvLastJappaCaption.text = "Unable to calculate days from date ${lastJappaTag.date}"
            return
        }

        val todayStart = startOfDay(Date())
        val lastSaleStart = startOfDay(parsedLastDate)
        val diffMillis = todayStart.time - lastSaleStart.time
        val daysNotSaled = TimeUnit.MILLISECONDS.toDays(diffMillis).coerceAtLeast(0L)

        tvLastJappaCaption.text = when (daysNotSaled) {
            0L -> "Not saled for 0 days (Sold today)"
            1L -> "Not saled for 1 day from last date to today"
            else -> "Not saled for $daysNotSaled days from last date to today"
        }
    }

    private fun showLoading() {
        loadingOverlay.visibility = View.VISIBLE
        fabCamera.isEnabled = false
    }

    private fun hideLoading() {
        loadingOverlay.visibility = View.GONE
        fabCamera.isEnabled = true
    }

    override fun onStart() {
        super.onStart()
        findViewById<TextView>(R.id.tvAppTitle).setOnClickListener {
            val menuView = layoutInflater.inflate(R.layout.dialog_menu, null)

            val dialog = MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
                .setTitle("Menu Options")
                .setView(menuView)
                .show()

            menuView.findViewById<TextView>(R.id.menuFilter).setOnClickListener {
                dialog.dismiss()
                showFilterDialog()
            }
            menuView.findViewById<TextView>(R.id.menuPercentage).setOnClickListener {
                dialog.dismiss()
                showPercentageDialog()
            }
            menuView.findViewById<TextView>(R.id.menuExport).setOnClickListener {
                dialog.dismiss()
                exportDataToExcel()
            }
            menuView.findViewById<TextView>(R.id.menuDeleteRows).setOnClickListener {
                dialog.dismiss()
                showDeleteRowsDialog()
            }
            menuView.findViewById<TextView>(R.id.menuClear).setOnClickListener {
                dialog.dismiss()
                clearAllData()
            }
        }
    }

    private fun escapeHtml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    private fun cleanJappaAmount(rawJappa: String): String {
        val trimmed = rawJappa.trim()
        if (trimmed == "-" || trimmed.isEmpty()) return "-"
        val withoutPrefix = trimmed.replace(Regex("^[Ee]+"), "").trim()
        return withoutPrefix.ifEmpty { "-" }
    }

    private fun formatDateForExcel(rawDate: String): String {
        val trimmed = rawDate.trim()
        if (trimmed == "-" || trimmed.isEmpty()) return "-"

        val inputFormats = listOf(
            SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()),
            SimpleDateFormat("MM/dd/yyyy", Locale.getDefault()),
            SimpleDateFormat("d/M/yyyy", Locale.getDefault()),
            SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        )
        val outputFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

        for (fmt in inputFormats) {
            fmt.isLenient = false
            try {
                val parsed = fmt.parse(trimmed)
                if (parsed != null) {
                    return outputFormat.format(parsed)
                }
            } catch (_: Exception) {
            }
        }
        return trimmed
    }

    private fun exportDataToExcel() {
        lifecycleScope.launch(Dispatchers.IO) {
            val allTags = database.priceTagDao().getAllTags()
            if (allTags.isEmpty()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "No data available to export", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                val sb = StringBuilder()
                sb.append(
                    """
                    <html xmlns:o="urn:schemas-microsoft-com:office:office"
                          xmlns:x="urn:schemas-microsoft-com:office:excel"
                          xmlns="http://www.w3.org/TR/REC-html40">
                    <head>
                        <meta http-equiv="content-type" content="application/vnd.ms-excel; charset=utf-8" />
                        <style>
                            table {
                                border-collapse: collapse;
                                width: 100%;
                            }
                            th, td {
                                border: 1px solid #334155;
                                padding: 8px 12px;
                                text-align: center;
                                vertical-align: middle;
                                mso-generic-text-alignment: center;
                                mso-generic-vertical-alignment: center;
                            }
                            th {
                                font-weight: bold;
                                background-color: #E2E8F0;
                                color: #0F172A;
                            }
                            .text-col {
                                mso-number-format: "\@";
                            }
                            .date-col {
                                mso-number-format: "dd\/mm\/yyyy";
                            }
                        </style>
                    </head>
                    <body>
                        <table>
                            <thead>
                                <tr>
                                    <th class="text-col">No.</th>
                                    <th class="text-col">Salesman</th>
                                    <th class="text-col">Barcode</th>
                                    <th class="text-col">Mill Rate</th>
                                    <th class="text-col">Bill No.</th>
                                    <th class="date-col">Date</th>
                                    <th class="text-col">Jappa</th>
                                </tr>
                            </thead>
                            <tbody>
                    """.trimIndent()
                )

                for (tag in allTags) {
                    val noVal = escapeHtml(tag.no.trim())
                    val salesmanVal = escapeHtml(tag.salesman.trim())
                    val barcodeVal = escapeHtml(tag.barcode.trim())
                    val millRateVal = escapeHtml(tag.millRate.trim())
                    val billNoVal = escapeHtml(tag.billNo.trim())
                    val dateVal = escapeHtml(formatDateForExcel(tag.date))
                    val jappaVal = escapeHtml(cleanJappaAmount(tag.jappa))

                    sb.append(
                        """
                        <tr>
                            <td class="text-col">$noVal</td>
                            <td class="text-col">$salesmanVal</td>
                            <td class="text-col">$barcodeVal</td>
                            <td class="text-col">$millRateVal</td>
                            <td class="text-col">$billNoVal</td>
                            <td class="date-col">$dateVal</td>
                            <td class="text-col">$jappaVal</td>
                        </tr>
                        """.trimIndent()
                    )
                }

                sb.append(
                    """
                            </tbody>
                        </table>
                    </body>
                    </html>
                    """.trimIndent()
                )

                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val fileName = "PriceTagData_$timestamp.xls"

                val fos: OutputStream? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/vnd.ms-excel")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    uri?.let { contentResolver.openOutputStream(it) }
                } else {
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val file = File(downloadsDir, fileName)
                    FileOutputStream(file)
                }

                fos?.use {
                    it.write(sb.toString().toByteArray(Charsets.UTF_8))
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Exported to Downloads/$fileName", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showFilterDialog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val allTags = database.priceTagDao().getAllTags()

            val availableMonths = allTags.mapNotNull { tag ->
                val parts = tag.date.split("/")
                if (parts.size == 3) "${parts[1]}/${parts[2]}" else null
            }.distinct().sorted()

            val spinnerOptions = mutableListOf("All Months")
            spinnerOptions.addAll(availableMonths)

            withContext(Dispatchers.Main) {
                val view = layoutInflater.inflate(R.layout.dialog_filter, null)

                val spinnerMonth = view.findViewById<AutoCompleteTextView>(R.id.spinnerFilterMonth)
                val etDate = view.findViewById<EditText>(R.id.etFilterDate)
                val etBarcode = view.findViewById<EditText>(R.id.etFilterBarcode)
                val etBillNo = view.findViewById<EditText>(R.id.etFilterBillNo)
                val etJappa = view.findViewById<EditText>(R.id.etFilterJappa)
                val etMillRate = view.findViewById<EditText>(R.id.etFilterMillRate)
                val etSalesman = view.findViewById<EditText>(R.id.etFilterSalesman)

                val adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, spinnerOptions)
                spinnerMonth.setAdapter(adapter)

                val activeMonth = activeFilters["month"]
                if (!activeMonth.isNullOrEmpty()) {
                    spinnerMonth.setText(activeMonth, false)
                } else {
                    spinnerMonth.setText("All Months", false)
                }

                etDate.setText(activeFilters["date"] ?: "")
                etBarcode.setText(activeFilters["barcode"] ?: "")
                etBillNo.setText(activeFilters["billNo"] ?: "")
                etJappa.setText(activeFilters["jappa"] ?: "")
                etMillRate.setText(activeFilters["millRate"] ?: "")
                etSalesman.setText(activeFilters["salesman"] ?: "")

                MaterialAlertDialogBuilder(this@MainActivity, R.style.RoundedDialogTheme)
                    .setTitle("Filter Data")
                    .setView(view)
                    .setPositiveButton("Apply") { _, _ ->
                        val selectedMonth = spinnerMonth.text.toString()
                        if (selectedMonth == "All Months" || selectedMonth.isEmpty()) {
                            activeFilters.remove("month")
                        } else {
                            activeFilters["month"] = selectedMonth
                        }

                        activeFilters["date"] = etDate.text.toString().trim()
                        activeFilters["barcode"] = etBarcode.text.toString().trim()
                        activeFilters["billNo"] = etBillNo.text.toString().trim()
                        activeFilters["jappa"] = etJappa.text.toString().trim()
                        activeFilters["millRate"] = etMillRate.text.toString().trim()
                        activeFilters["salesman"] = etSalesman.text.toString().trim()

                        refreshTable()
                    }
                    .setNeutralButton("Clear") { _, _ ->
                        activeFilters.clear()
                        refreshTable()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun showPercentageDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_percentage, null)
        val etPercentage = view.findViewById<EditText>(R.id.etPercentage)

        MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setTitle("Set Cut off Percentage")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val value = etPercentage.text.toString().toDoubleOrNull() ?: 0.0
                cutoffPercentage = value

                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putFloat(CUTOFF_PERCENT_KEY, value.toFloat()).apply()

                switchCutOff.text = "Apply Cut Off ($cutoffPercentage%)"
                if (!switchCutOff.isChecked && cutoffPercentage > 0) {
                    switchCutOff.isChecked = true
                }
                updateTableTotalRow()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearAllData() {
        val view = layoutInflater.inflate(R.layout.dialog_password, null)
        val etPassword = view.findViewById<EditText>(R.id.etPassword)

        MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setTitle("Authentication Required")
            .setMessage("Enter password to clear all data.")
            .setView(view)
            .setPositiveButton("Clear Data") { _, _ ->
                val enteredPassword = etPassword.text.toString().trim()

                val currentTime4Digit = SimpleDateFormat("hhmm", Locale.getDefault()).format(Date())
                val currentTime3Digit = SimpleDateFormat("hmm", Locale.getDefault()).format(Date())

                if (enteredPassword == currentTime4Digit || enteredPassword == currentTime3Digit) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        database.priceTagDao().deleteAllTags()
                        activeFilters.clear()

                        withContext(Dispatchers.Main) {
                            selectedRowId = null
                            serialIndex = 1
                            refreshTable()
                            Toast.makeText(this@MainActivity, "All Data Cleared", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Incorrect Password!", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDeleteRowsDialog() {
        lifecycleScope.launch(Dispatchers.IO) {
            val allTags = database.priceTagDao().getAllTags()

            withContext(Dispatchers.Main) {
                if (allTags.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No data available to delete", Toast.LENGTH_SHORT).show()
                    return@withContext
                }

                val items = allTags.map { tag ->
                    "${tag.no}   •   ${tag.barcode}   •   ${tag.billNo}\n"
                }.toTypedArray()

                val checkedItems = BooleanArray(allTags.size) { false }
                val selectedIds = mutableListOf<Int>()

                MaterialAlertDialogBuilder(this@MainActivity, R.style.RoundedDialogTheme)
                    .setTitle("Delete Specific Rows")
                    .setMultiChoiceItems(items, checkedItems) { _, which, isChecked ->
                        checkedItems[which] = isChecked
                    }
                    .setPositiveButton("Delete Selected") { _, _ ->
                        selectedIds.clear()
                        for (i in checkedItems.indices) {
                            if (checkedItems[i]) {
                                selectedIds.add(allTags[i].id)
                            }
                        }

                        if (selectedIds.isNotEmpty()) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                database.priceTagDao().deleteTagsByIds(selectedIds)
                                withContext(Dispatchers.Main) {
                                    if (selectedRowId in selectedIds) {
                                        selectedRowId = null
                                    }
                                    Toast.makeText(this@MainActivity, "${selectedIds.size} row(s) deleted", Toast.LENGTH_SHORT).show()
                                    refreshTable()
                                }
                            }
                        } else {
                            Toast.makeText(this@MainActivity, "No rows selected", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun showEditDialog(tag: PriceTag) {
        val view = layoutInflater.inflate(R.layout.dialog_edit_row, null)

        val etDate = view.findViewById<EditText>(R.id.etEditDate)
        val etBarcode = view.findViewById<EditText>(R.id.etEditBarcode)
        val etBillNo = view.findViewById<EditText>(R.id.etEditBillNo)
        val etJappa = view.findViewById<EditText>(R.id.etEditJappa)
        val etMillRate = view.findViewById<EditText>(R.id.etEditMillRate)
        val etSalesman = view.findViewById<EditText>(R.id.etEditSalesman)

        etDate.setText(if (tag.date == "-") "" else tag.date)
        etBarcode.setText(if (tag.barcode == "-") "" else tag.barcode)
        etBillNo.setText(if (tag.billNo == "-") "" else tag.billNo)
        etJappa.setText(if (tag.jappa == "-") "" else tag.jappa)
        etMillRate.setText(if (tag.millRate == "-") "" else tag.millRate)
        etSalesman.setText(if (tag.salesman == "-") "" else tag.salesman)

        MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setTitle("Edit Row ${tag.no}")
            .setView(view)
            .setPositiveButton("Save Changes") { _, _ ->
                val updatedTag = tag.copy(
                    date = etDate.text.toString().trim().ifEmpty { "-" },
                    barcode = etBarcode.text.toString().trim().ifEmpty { "-" },
                    billNo = etBillNo.text.toString().trim().ifEmpty { "-" },
                    jappa = etJappa.text.toString().trim().ifEmpty { "-" },
                    millRate = etMillRate.text.toString().trim().ifEmpty { "-" },
                    salesman = etSalesman.text.toString().trim().ifEmpty { "-" }
                )

                lifecycleScope.launch(Dispatchers.IO) {
                    database.priceTagDao().updateTag(updatedTag)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Row Updated", Toast.LENGTH_SHORT).show()
                        refreshTable()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showOriginalImage(tag: PriceTag) {
        if (tag.imagePath == "-" || tag.imagePath.isEmpty()) {
            Toast.makeText(this, "No image found", Toast.LENGTH_SHORT).show()
            return
        }

        currentTagForSecondImage = tag
        val view = layoutInflater.inflate(R.layout.dialog_image_viewer, null)
        val tvTitle = view.findViewById<TextView>(R.id.tvImageTitle)
        val tvDate = view.findViewById<TextView>(R.id.tvImageDate)
        val photoView1 = view.findViewById<PhotoView>(R.id.photoView1)
        val photoView2 = view.findViewById<PhotoView>(R.id.photoView2)
        val btnAddSecondImage = view.findViewById<ImageView>(R.id.btnAddSecondImage)

        tvTitle.text = tag.imageTitle
        tvDate.text = "Captured: ${tag.imageDate}"

        val file1 = File(tag.imagePath)
        if (file1.exists()) {
            photoView1.setImageURI(Uri.fromFile(file1))
        }

        if (tag.secondImagePath != "-" && tag.secondImagePath.isNotEmpty()) {
            val file2 = File(tag.secondImagePath)
            if (file2.exists()) {
                photoView2.setImageURI(Uri.fromFile(file2))
                photoView2.visibility = View.VISIBLE
            }
        } else {
            photoView2.visibility = View.GONE
        }

        btnAddSecondImage.setOnClickListener {
            secondImageLauncher.launch("image/*")
        }

        MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setView(view)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun loadSavedData() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        cutoffPercentage = prefs.getFloat(CUTOFF_PERCENT_KEY, 0f).toDouble()
        val isCutoffEnabled = prefs.getBoolean(CUTOFF_SWITCH_KEY, false)
        val isLastJappaSavedVisible = prefs.getBoolean(LAST_JAPPA_VISIBLE_KEY, true)
        val savedCardColor = prefs.getInt(LAST_JAPPA_COLOR_KEY, premiumPaletteColors.first())

        switchCutOff.text = "Apply Cut Off ($cutoffPercentage%)"
        switchCutOff.isChecked = isCutoffEnabled
        setLastJappaCardEnabled(isLastJappaSavedVisible, showFeedback = false)
        applyLastJappaCardTheme(savedCardColor, persist = false)

        lifecycleScope.launch(Dispatchers.IO) {
            val allTags = database.priceTagDao().getAllTags()
            serialIndex = allTags.size + 1

            withContext(Dispatchers.Main) {
                refreshTable()
            }
        }
    }

    private fun refreshTable() {
        lifecycleScope.launch(Dispatchers.IO) {
            val allTags = database.priceTagDao().getAllTags()

            var needsUpdate = false
            val reindexedTags = allTags.mapIndexed { index, tag ->
                val expectedNo = (index + 1).toString()
                if (tag.no != expectedNo) {
                    needsUpdate = true
                    tag.copy(no = expectedNo)
                } else {
                    tag
                }
            }
            if (needsUpdate) {
                for (tag in reindexedTags) {
                    database.priceTagDao().updateTag(tag)
                }
            }
            serialIndex = reindexedTags.size + 1

            val filteredTags = reindexedTags.filter { tag ->
                var matches = true
                if (activeFilters["month"]?.isNotEmpty() == true) matches = matches && tag.date.contains(activeFilters["month"]!!)
                if (activeFilters["date"]?.isNotEmpty() == true) matches = matches && tag.date == activeFilters["date"]
                if (activeFilters["barcode"]?.isNotEmpty() == true) matches = matches && tag.barcode.contains(activeFilters["barcode"]!!, true)
                if (activeFilters["billNo"]?.isNotEmpty() == true) matches = matches && tag.billNo.contains(activeFilters["billNo"]!!, true)
                if (activeFilters["jappa"]?.isNotEmpty() == true) matches = matches && tag.jappa.contains(activeFilters["jappa"]!!, true)
                if (activeFilters["millRate"]?.isNotEmpty() == true) matches = matches && tag.millRate.contains(activeFilters["millRate"]!!, true)
                if (activeFilters["salesman"]?.isNotEmpty() == true) matches = matches && tag.salesman.contains(activeFilters["salesman"]!!, true)
                matches
            }

            withContext(Dispatchers.Main) {
                updateLastJappaSummary(filteredTags)

                if (activeFilters.isNotEmpty()) {
                    val filterSummary = activeFilters.entries.joinToString(", ") { "${it.key}: ${it.value}" }
                    tvFilterHint.text = "🔍 Active Filter(s): $filterSummary"
                    cardFilterHint.visibility = View.VISIBLE
                } else {
                    cardFilterHint.visibility = View.GONE
                }

                val childCount = tableLayout.childCount
                if (childCount > 1) {
                    tableLayout.removeViews(1, childCount - 1)
                }
                rowViewsByTagId.clear()

                totalJappaAmount = 0
                displayedRowIndex = 0
                totalTableRow = null

                for (tag in filteredTags) {
                    if (tag.jappa != "-") {
                        val amountString = tag.jappa.replace(Regex("[^0-9]"), "")
                        totalJappaAmount += (amountString.toIntOrNull() ?: 0)
                    }
                    addRowToTable(tag)
                }

                updateTableTotalRow()
            }
        }
    }

    private fun applyRowHighlight(row: TableRow, rowPositionIndex: Int, isSelected: Boolean) {
        if (isSelected) {
            row.setBackgroundColor(Color.parseColor("#DBEAFE"))
        } else {
            val bgColor = if (rowPositionIndex % 2 == 0) R.color.tableRowBg1 else R.color.tableRowBg2
            row.setBackgroundColor(ContextCompat.getColor(this, bgColor))
        }
    }

    private fun selectTableRow(tagId: Int) {
        val previousSelectedId = selectedRowId
        selectedRowId = if (previousSelectedId == tagId) null else tagId

        rowViewsByTagId.forEach { (id, rowView) ->
            val positionIndex = (rowView.tag as? Int) ?: 0
            applyRowHighlight(rowView, positionIndex, isSelected = (id == selectedRowId))
        }
    }

    private fun showImageOptions() {
        val optionsView = layoutInflater.inflate(R.layout.dialog_image_options, null)

        val dialog = MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setView(optionsView)
            .show()

        optionsView.findViewById<ImageView>(R.id.btnManualEntry).setOnClickListener {
            dialog.dismiss()
            showManualEntryDialog()
        }

        optionsView.findViewById<TextView>(R.id.optionGallery).setOnClickListener {
            dialog.dismiss()
            galleryLauncher.launch("image/*")
        }

        optionsView.findViewById<TextView>(R.id.optionCamera).setOnClickListener {
            dialog.dismiss()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchCamera()
            } else {
                requestPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    private fun showManualEntryDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_manual_entry, null)

        val etDate = view.findViewById<EditText>(R.id.etManualDate)
        val etSalesman = view.findViewById<EditText>(R.id.etManualSalesman)
        val etBarcode = view.findViewById<EditText>(R.id.etManualBarcode)
        val etMillRate = view.findViewById<EditText>(R.id.etManualMillRate)
        val etBillNo = view.findViewById<EditText>(R.id.etManualBillNo)
        val etJappa = view.findViewById<EditText>(R.id.etManualJappa)

        val currentDate = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date())
        etDate.setText(currentDate)

        MaterialAlertDialogBuilder(this, R.style.RoundedDialogTheme)
            .setTitle("Manual Entry")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val date = etDate.text.toString().trim().ifEmpty { "-" }
                val salesman = etSalesman.text.toString().trim().ifEmpty { "-" }
                val barcode = etBarcode.text.toString().trim().ifEmpty { "-" }
                val millRate = etMillRate.text.toString().trim().ifEmpty { "-" }
                val billNo = etBillNo.text.toString().trim().ifEmpty { "-" }
                val jappa = etJappa.text.toString().trim().ifEmpty { "-" }

                val currentIndex = (serialIndex++).toString()
                val imageDateStr = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date())

                lifecycleScope.launch(Dispatchers.IO) {
                    val newTag = PriceTag(
                        no = currentIndex,
                        salesman = salesman,
                        barcode = barcode,
                        millRate = millRate,
                        billNo = billNo,
                        date = date,
                        jappa = jappa,
                        imagePath = "-",
                        imageTitle = "Manual Entry",
                        imageDate = imageDateStr
                    )
                    database.priceTagDao().insertTag(newTag)

                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Manual Entry Saved!", Toast.LENGTH_SHORT).show()
                        refreshTable()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchCamera() {
        val tempFile = File(cacheDir, "temp_image_${System.currentTimeMillis()}.jpg")
        tempImageUri = FileProvider.getUriForFile(this, "${packageName}.provider", tempFile)
        cameraLauncher.launch(tempImageUri)
    }

    private fun saveImageLocally(uri: Uri): String {
        return try {
            val inputStream = contentResolver.openInputStream(uri)
            val file = File(filesDir, "tag_img_${System.currentTimeMillis()}.jpg")
            val outputStream = FileOutputStream(file)
            inputStream?.copyTo(outputStream)
            inputStream?.close()
            outputStream.close()
            file.absolutePath
        } catch (e: Exception) {
            "-"
        }
    }

    private fun saveImageToPublicGallery(sourceFile: File): String {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "PriceTag_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PriceTagReader")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                contentResolver.openOutputStream(it)?.use { outputStream ->
                    sourceFile.inputStream().use { inputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                }
                it.toString()
            } ?: sourceFile.absolutePath
        } catch (e: Exception) {
            sourceFile.absolutePath
        }
    }

    private fun getImageMetadata(uri: Uri): Pair<String, String> {
        var title = "Captured Image"
        var date = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date())

        try {
            val cursor = contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        val name = it.getString(nameIndex)
                        if (!name.isNullOrEmpty()) title = name
                    }

                    val dateIndex = it.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                    if (dateIndex != -1) {
                        val timestamp = it.getLong(dateIndex)
                        if (timestamp > 0) {
                            date = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(timestamp))
                        }
                    }
                }
            }
        } catch (e: Exception) {

        }
        return Pair(title, date)
    }

    private fun processImage(uri: Uri, isFromCamera: Boolean) {
        val localImagePath = saveImageLocally(uri)

        if (isFromCamera) {
            val file = File(localImagePath)
            if (file.exists()) {
                saveImageToPublicGallery(file)
            }
        }

        val metadata = getImageMetadata(uri)

        val image = InputImage.fromFilePath(this, uri)
        val barcodeScanner = BarcodeScanning.getClient()
        val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        var barcodeValue = "-"

        barcodeScanner.process(image)
            .addOnSuccessListener { barcodes ->
                if (barcodes.isNotEmpty()) {
                    barcodeValue = barcodes[0].rawValue ?: "-"
                }

                textRecognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        extractAndAddData(visionText, barcodeValue, localImagePath, metadata.first, metadata.second)
                    }
                    .addOnFailureListener {
                        hideLoading()
                        Toast.makeText(this, "Text Recognition Failed", Toast.LENGTH_SHORT).show()
                    }
            }
            .addOnFailureListener {
                hideLoading()
                Toast.makeText(this, "Barcode Scan Failed", Toast.LENGTH_SHORT).show()
            }
    }

    private fun extractAndAddData(visionText: Text, barcodeScanResult: String, localImagePath: String, imgTitle: String, imgDate: String) {
        val rawText = visionText.text
        val flatText = rawText.replace("\n", " ").replace(Regex("\\s+"), " ")
        val noSpaceText = rawText.replace(Regex("\\s+"), "")

        val dateRegex = Regex("(\\d{2}/\\d{2}/\\d{4})")
        val date = dateRegex.find(rawText)?.groupValues?.get(1) ?: "-"

        val jappaRegex = Regex("\\b(E\\d+)\\b", RegexOption.IGNORE_CASE)
        val jappa = jappaRegex.find(rawText)?.groupValues?.get(1) ?: "-"

        var barcode = barcodeScanResult
        if (barcode == "-" || barcode.isEmpty()) {
            val textBarcodeRegex = Regex("(\\d-\\d{2}-\\d{4})")
            barcode = textBarcodeRegex.find(noSpaceText)?.groupValues?.get(1) ?: "-"
        }

        var millRate = "-"
        val vrpRegex = Regex("VRP.*?(\\d+)\\s*/\\s*-", RegexOption.IGNORE_CASE)
        val vrpMatch = vrpRegex.find(flatText)

        if (vrpMatch != null) {
            millRate = vrpMatch.groupValues[1]
        } else {
            val generalRateRegex = Regex("(\\d+)\\s*/\\s*-")
            val matches = generalRateRegex.findAll(flatText).toList()
            if (matches.isNotEmpty()) {
                millRate = matches.last().groupValues[1]
            }
        }

        var billNo = "-"
        val billRegex = Regex("Bill.*?(\\d{5,6})", RegexOption.IGNORE_CASE)
        val billMatch = billRegex.find(flatText)

        if (billMatch != null) {
            billNo = billMatch.groupValues[1]
        } else {
            val fallbackMatches = Regex("\\b(\\d{5,6})\\b").findAll(flatText).toList()
            if (fallbackMatches.isNotEmpty()) {
                billNo = fallbackMatches.first().groupValues[1]
            }
        }

        var salesmanNo = "-"
        val threeDigitBlocks = mutableListOf<Pair<String, Rect>>()

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                for (element in line.elements) {
                    val text = element.text
                    if (text.matches(Regex("\\b\\d{3}\\b"))) {
                        element.boundingBox?.let { rect ->
                            threeDigitBlocks.add(Pair(text, rect))
                        }
                    }
                }
            }
        }

        if (threeDigitBlocks.isNotEmpty()) {
            val topMostBlock = threeDigitBlocks.minByOrNull { it.second.top }
            salesmanNo = topMostBlock?.first ?: "-"
        }

        val currentIndex = (serialIndex++).toString()

        lifecycleScope.launch(Dispatchers.IO) {
            val newTag = PriceTag(
                no = currentIndex,
                salesman = salesmanNo,
                barcode = barcode,
                millRate = millRate,
                billNo = billNo,
                date = date,
                jappa = jappa,
                imagePath = localImagePath,
                imageTitle = imgTitle,
                imageDate = imgDate
            )
            database.priceTagDao().insertTag(newTag)

            withContext(Dispatchers.Main) {
                hideLoading()
                Toast.makeText(this@MainActivity, "Tag Saved!", Toast.LENGTH_SHORT).show()
                refreshTable()
            }
        }
    }

    private fun addRowToTable(tag: PriceTag) {
        val currentRowPosition = displayedRowIndex
        val row = TableRow(this).apply {
            this.tag = currentRowPosition
            applyRowHighlight(this, currentRowPosition, isSelected = (tag.id == selectedRowId))

            isClickable = true
            isLongClickable = true
            setOnClickListener {
                selectTableRow(tag.id)
            }
            setOnLongClickListener {
                selectTableRow(tag.id)
                showEditDialog(tag)
                true
            }
        }

        val dataList = listOf(tag.no, tag.salesman, tag.barcode, tag.millRate, tag.billNo, tag.date, tag.jappa, "IMAGE_ICON")
        val hasMissingData = tag.salesman == "-" || tag.barcode == "-" || tag.millRate == "-" || tag.billNo == "-" || tag.date == "-" || tag.jappa == "-"

        for (text in dataList) {
            if (text == "IMAGE_ICON") {
                val imageView = ImageView(this).apply {
                    setImageResource(android.R.drawable.ic_menu_gallery)
                    setPadding(16, 24, 16, 24)
                    setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.primaryColor))
                    layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)

                    setOnClickListener {
                        selectTableRow(tag.id)
                        showOriginalImage(tag)
                    }
                }
                row.addView(imageView)
            } else {
                val textView = TextView(this).apply {
                    this.text = text
                    setPadding(16, 24, 16, 24)

                    if (hasMissingData) {
                        setTextColor(Color.parseColor("#D32F2F"))
                    } else {
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textSecondary))
                    }

                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)
                    gravity = Gravity.CENTER
                }
                row.addView(textView)
            }
        }

        rowViewsByTagId[tag.id] = row
        tableLayout.addView(row)
        displayedRowIndex++
    }

    private fun updateTableTotalRow() {
        totalTableRow?.let { tableLayout.removeView(it) }

        totalTableRow = TableRow(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.tableTotalBg))
        }

        for (i in 0..4) {
            val emptyView = TextView(this).apply {
                layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)
            }
            totalTableRow?.addView(emptyView)
        }

        val labelView = TextView(this).apply {
            text = "Total:"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textPrimary))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(16, 24, 16, 24)
            layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER
        }
        totalTableRow?.addView(labelView)

        val totalView = TextView(this).apply {
            var displayText = "$totalJappaAmount"

            if (switchCutOff.isChecked && cutoffPercentage > 0) {
                val discount = totalJappaAmount * (cutoffPercentage / 100.0)
                val finalAmt = totalJappaAmount - discount
                displayText = "$totalJappaAmount - $cutoffPercentage% = ${String.format("%.1f", finalAmt)}"
            }

            text = displayText
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textSuccess))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(16, 24, 16, 24)
            layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)
            gravity = Gravity.CENTER
        }
        totalTableRow?.addView(totalView)

        val emptyViewEnd = TextView(this).apply {
            layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.MATCH_PARENT, TableRow.LayoutParams.WRAP_CONTENT)
        }
        totalTableRow?.addView(emptyViewEnd)

        tableLayout.addView(totalTableRow)
    }
}
