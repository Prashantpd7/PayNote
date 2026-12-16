package dev.quickupi

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.text.InputType
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun LinearLayout.label(value: String) = TextView(context).apply { text = value; addView(this) }
internal fun LinearLayout.input(initial: String, hintText: String, kind: Int = InputType.TYPE_CLASS_TEXT) =
    EditText(context).apply { inputType = kind; hint = hintText; setText(initial); addView(this) }
internal fun LinearLayout.button(title: String, click: () -> Unit) = Button(context).apply {
    text = title; isAllCaps = false; setOnClickListener { click() }; addView(this)
}
/** Darken the screen behind a pop-up, so its edges are easy to see. */
internal fun android.app.Dialog.shade(amount: Float = 0.45f): android.app.Dialog = apply {
    fun applyDim() = window?.let { w ->
        w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        w.setDimAmount(amount)
    }
    if (isShowing) applyDim()
    else if (this is AlertDialog) setOnShowListener { applyDim() }
    else applyDim()
}

internal fun Context.datePicker(value: String, selected: (String) -> Unit) {
    val date = runCatching { LocalDate.parse(value) }.getOrDefault(LocalDate.now())
    DatePickerDialog(this,{ _,y,m,d -> selected(LocalDate.of(y,m+1,d).toString()) },date.year,date.monthValue-1,date.dayOfMonth).shade().show()
}

internal class ExpenseFields(private val parent: LinearLayout, schema: JSONObject, category: String,
                            previous: JSONObject, add: ((String, (Boolean) -> Unit) -> Unit)?,
                            private val changed: (() -> Unit)? = null,
                            afterCategory: ((LinearLayout) -> Unit)? = null) {
    private val values = linkedMapOf<String, () -> Any>()
    private var selectedCategory = category
    val category get() = selectedCategory
    // Sections that must be filled before a payment can start.
    private val requiredText = mutableListOf<Pair<String, EditText>>()
    private var categoryButton: Button? = null
    private var categoryBackground: android.graphics.drawable.Drawable? = null
    private var categoryTextColor = 0

    fun fieldsFilled() = selectedCategory.isNotBlank() && requiredText.all { it.second.text.toString().isNotBlank() }

    /** Puts a red mark on every empty section. */
    fun markMissing() {
        requiredText.forEach { (name, input) ->
            input.error = if (input.text.toString().isBlank()) "$name is needed." else null
        }
        categoryError(selectedCategory.isBlank())
        if (!fieldsFilled()) Toast.makeText(parent.context,"Fill every section before continuing.",Toast.LENGTH_SHORT).show()
    }

    private fun categoryError(on: Boolean) {
        val b = categoryButton ?: return
        if (on) {
            b.setBackgroundResource(R.drawable.field_error)
            b.setTextColor(android.graphics.Color.parseColor("#A43334"))
        } else {
            categoryBackground?.let { b.background = it }
            b.setTextColor(categoryTextColor)
        }
    }
    fun extras() = JSONObject(previousValues.toString()).apply { values.forEach { (id,read) -> put(id,read()) } }
    private val previousValues = previous
    init {
        parent.removeAllViews()
        val categories = schema.optJSONObject("Category")?.options().orEmpty().toMutableList()
        val select = Button(parent.context).apply { text = category.ifBlank { "Choose category" }; isAllCaps = false }
        parent.addView(select)
        categoryButton = select
        categoryBackground = select.background
        categoryTextColor = select.currentTextColor
        select.setOnClickListener {
            val choices = if (add == null) categories else categories + "Add category…"
            AlertDialog.Builder(parent.context).setTitle("Category").setItems(choices.toTypedArray()) { _,i ->
                if (i < categories.size) {
                    selectedCategory = categories[i]; select.text = selectedCategory
                    categoryError(false); changed?.invoke()
                } else {
                    val input = EditText(parent.context).apply { hint = "Category name" }
                    AlertDialog.Builder(parent.context).setTitle("Add category").setView(input)
                        .setNegativeButton("Cancel",null).setPositiveButton("Add") { _,_ ->
                            val name = input.text.toString().trim()
                            add?.invoke(name) { ok -> if (ok) {
                                if (name !in categories) categories.add(name)
                                selectedCategory = name; select.text = name
                                categoryError(false); changed?.invoke()
                            } }
                        }.show().shade()
                }
            }.show().shade()
        }
        if (schema.length() == 0) {
            select.isEnabled = false
            select.text = category.ifBlank { "Connect Notion to load categories" }
        }
        afterCategory?.invoke(parent)
        for (f in schema.extraFields()) {
            val id = f.getString("id")
            val name = f.getString("name")
            val type = f.getString("type")
            val value = previous.optString(id)
            // Locked and managed columns (Comment, Day, Statement order, formulas, rollups,
            // created time) are hidden: never shown as a greyed-out "Managed in Notion" row.
            if (f.isSpecial(schema) || type !in editableTypes) continue
            parent.label(name)
            when {
                type == "checkbox" -> {
                    val box = Switch(parent.context)
                    box.isChecked = previous.optBoolean(id)
                    parent.addView(box)
                    values[id] = { box.isChecked }
                }
                type == "select" || type == "date" -> {
                    var current = value
                    val b = Button(parent.context).apply { text = current.ifBlank { "Choose $name" }; isAllCaps = false }
                    parent.addView(b)
                    val choose: (String) -> Unit = { current = it; b.text = it }
                    b.setOnClickListener {
                        if (type == "date") parent.context.datePicker(current,choose)
                        else AlertDialog.Builder(parent.context).setTitle(name).setItems(f.options().toTypedArray()) { _,i -> choose(f.options()[i]) }.show().shade()
                    }
                    values[id] = { current }
                }
                type == "multi_select" -> {
                    val strip = LinearLayout(parent.context)
                    parent.addView(HorizontalScrollView(parent.context).apply {
                        isHorizontalScrollBarEnabled = true
                        addView(strip)
                    })
                    val choices = f.options().map { option ->
                        ToggleButton(parent.context).apply {
                            textOn = option
                            textOff = option
                            isAllCaps = false
                            val saved = previous.optJSONArray(id)
                            isChecked = saved != null && (0 until saved.length()).any { saved.optString(it) == option }
                            text = option
                            val density = resources.displayMetrics.density
                            val tint = android.content.res.ColorStateList(
                                arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),
                                intArrayOf(0xffa6ddc9.toInt(),0xffedf4f0.toInt()))
                            setBackgroundResource(R.drawable.card)
                            backgroundTintList = tint
                            setPadding((12*density).toInt(),0,(12*density).toInt(),0)
                            strip.addView(this, LinearLayout.LayoutParams(-2,(48*density).toInt()).apply {
                                marginEnd = (6*density).toInt()
                            })
                        }
                    }
                    values[id] = { JSONArray(choices.filter { it.isChecked }.map { it.text.toString() }) }
                }
                else -> {
                    val kind = when(type) {
                        "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                        "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                        "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                        "phone_number" -> InputType.TYPE_CLASS_PHONE
                        else -> InputType.TYPE_CLASS_TEXT
                    }
                    val input = parent.input(value,name,kind)
                    requiredText.add(name to input)
                    input.addTextChangedListener(object : android.text.TextWatcher {
                        override fun afterTextChanged(s: android.text.Editable?) { changed?.invoke() }
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    })
                    values[id] = { input.text.toString().trim() }
                }
            }
        }
    }
}
