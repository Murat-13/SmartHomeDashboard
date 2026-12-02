package com.example.smarthomedashboard

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object SensorCardFactory {
    data class CardViews(val card: FrameLayout, val resizeHandle: ImageView)

    /** Мягкая тень текста: читается и на цвете правила, и на графите. */
    const val SHADOW = 0x8C000000.toInt()

    /** Тонкая рамка «Сумерки» поверх фона карточки (тело прозрачное — цвет даёт фон). */
    fun hairline(context: Context) = DuskTile.TileDrawable(context.resources.displayMetrics.density).apply {
        painter.bodyColor = Color.TRANSPARENT
    }

    // Два шага позволяют Activity применить известный заряд после слоя батареи,
    // до построения текста и подключения обработчиков, как в исходном методе.
    fun createBase(
        context: Context,
        tileId: String,
        type: String,
        savedWidth: Int,
        savedHeight: Int
    ): FrameLayout {
        // Основной контейнер виджета
        val card = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(savedWidth, savedHeight)
            tag = tileId
            elevation = 8f
            // «Сумерки»: полупрозрачный графит; правило цвета пользователя по-прежнему красит весь фон.
            setBackgroundColor(DuskTile.BODY)
            foreground = hairline(context)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height,
                        DuskTile.radius(view.resources.displayMetrics.density, view.width.toFloat(), view.height.toFloat()))
                }
            }
        }

        // Слой наполнения для батареи
        if (type == "battery") {
            val progressFill = View(context).apply {
                tag = "battery_progress_fill"
                layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
                setBackgroundColor(BatteryWidgetRenderer.FILL_OK)
            }
            card.addView(progressFill)
        }

        return card
    }

    fun addContent(
        context: Context,
        card: FrameLayout,
        type: String,
        title: String,
        fontSize: Int,
        savedHeight: Int,
        isEditMode: Boolean,
        currentTime: () -> Date = { Date() }
    ): CardViews {
        // Контейнер для текста
        val textContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setPadding(8, 8, 8, 8)
            tag = "sensor_text_container"
        }

        if (type == "clock") {
            val clockView = TextView(context).apply {
                tag = "clock_text"
                setTextColor(DuskTile.TEXT)
                gravity = Gravity.CENTER
                setShadowLayer(6f, 0f, 1f, SHADOW)
                typeface = DuskTile.font(context, 500)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, savedHeight * 0.4f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            textContainer.addView(clockView)

            val dateView = TextView(context).apply {
                tag = "clock_date"
                setTextColor(DuskTile.TEXT)
                gravity = Gravity.CENTER
                setShadowLayer(4f, 0f, 1f, SHADOW)
                typeface = DuskTile.font(context, 400)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, savedHeight * 0.15f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            textContainer.addView(dateView)

            val now = currentTime()
            clockView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
            dateView.text = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now)
        } else if (type == "weather") {
            buildCollapsedWeatherContent(context, textContainer, savedHeight)
        } else {
            // Заголовок виджета
            val titleView = TextView(context).apply {
                text = title
                textSize = SensorContentRenderer.fontSize(fontSize).toFloat()
                setTextColor(DuskTile.TEXT)
                gravity = Gravity.CENTER
                setShadowLayer(4f, 0f, 1f, SHADOW)
                typeface = DuskTile.font(context, 600)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                tag = "sensor_title"
            }
            textContainer.addView(titleView)
        }

        card.addView(textContainer)

        // Уголок изменения размера
        val resizeHandle = ImageView(context).apply {
            setImageResource(R.drawable.ic_resize)
            layoutParams = FrameLayout.LayoutParams(40, 40).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }
            visibility = if (isEditMode) View.VISIBLE else View.GONE
            setPadding(8, 8, 8, 8)
        }
        card.addView(resizeHandle)

        return CardViews(card, resizeHandle)
    }

    fun buildCollapsedWeatherContent(
        context: Context,
        textContainer: LinearLayout,
        savedHeight: Int
    ) {
        // Подробный прогноз меняет содержимое и свойства этого же контейнера.
        textContainer.removeAllViews()
        textContainer.orientation = LinearLayout.VERTICAL
        textContainer.gravity = Gravity.CENTER
        textContainer.setPadding(8, 8, 8, 8)
        val weatherIcon = TextView(context).apply {
            tag = "weather_icon"
            text = "☀️"
            setTextColor(DuskTile.TEXT)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, savedHeight * 0.35f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        textContainer.addView(weatherIcon)

        val tempView = TextView(context).apply {
            tag = "weather_temp"
            text = "—°C"
            setTextColor(DuskTile.TEXT)
            gravity = Gravity.CENTER
            typeface = DuskTile.font(context, 600)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, savedHeight * 0.25f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        textContainer.addView(tempView)

        val descView = TextView(context).apply {
            tag = "weather_desc"
            text = "Загрузка..."
            setTextColor(DuskTile.TEXT)
            typeface = DuskTile.font(context, 400)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, savedHeight * 0.12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        textContainer.addView(descView)
    }
}
