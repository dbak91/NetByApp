package uk.co.dbak91.netbyapp

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class WelcomeActivity : Activity() {

    private lateinit var prefs: FirewallPrefs
    private var currentStep = 1
    private var selectedPolicy = DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC
    private var selectedMode = NetworkMode.GLOBAL

    private lateinit var stepBadge: TextView
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var optionsContainer: LinearLayout
    private lateinit var backButton: Button
    private lateinit var nextButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()

        prefs = FirewallPrefs(this)
        selectedPolicy = prefs.defaultPolicy
        selectedMode = prefs.networkMode

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        applySystemBarInsets(root, dp(24))

        stepBadge = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#3B82F6"))
        }

        titleView = TextView(this).apply {
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(6), 0, dp(4))
        }

        subtitleView = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, 0, 0, dp(16))
        }

        optionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(stepBadge)
            addView(titleView)
            addView(subtitleView)
            addView(optionsContainer)
        }

        val scroll = ScrollView(this).apply {
            addView(contentColumn)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        backButton = Button(this).apply {
            text = "Back"
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedRect("#E2E8F0", null, 8)
            visibility = View.GONE
            setOnClickListener {
                if (currentStep > 1) {
                    currentStep--
                    renderStep()
                }
            }
        }

        nextButton = Button(this).apply {
            text = "Next"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = roundedRect("#2E7D32", null, 8)
            setOnClickListener { onNextClicked() }
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
            addView(backButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) })
            addView(nextButton, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
        }

        root.addView(scroll)
        root.addView(footer)
        setContentView(root)
        renderStep()
    }

    private fun renderStep() {
        optionsContainer.removeAllViews()
        if (currentStep == 1) {
            stepBadge.text = "STEP 1 OF 2"
            titleView.text = "Select Default Policy"
            subtitleView.text = "Choose how NetByApp treats apps by default when the firewall is active."

            optionsContainer.addView(buildOptionCard(
                title = "Block all and allow specific",
                description = "Strictest privacy. Every app is blocked from the internet unless you explicitly allow it.",
                selected = selectedPolicy == DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC
            ) {
                selectedPolicy = DefaultPolicy.BLOCK_ALL_ALLOW_SPECIFIC
                renderStep()
            })

            optionsContainer.addView(buildOptionCard(
                title = "Allow all and block specific",
                description = "Easiest setup. Apps keep normal internet access unless you specifically block them.",
                selected = selectedPolicy == DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC
            ) {
                selectedPolicy = DefaultPolicy.ALLOW_ALL_BLOCK_SPECIFIC
                renderStep()
            })

            backButton.visibility = View.GONE
            nextButton.text = "Next"
        } else {
            stepBadge.text = "STEP 2 OF 2"
            titleView.text = "Select Mode"
            subtitleView.text = "Choose whether rules apply globally or separately for Wi-Fi and mobile data."

            optionsContainer.addView(buildOptionCard(
                title = "Global setting for both Wi-Fi & mobile",
                description = "One rule per app across all networks. Lowest overhead and best battery life.",
                selected = selectedMode == NetworkMode.GLOBAL
            ) {
                selectedMode = NetworkMode.GLOBAL
                renderStep()
            })

            optionsContainer.addView(buildOptionCard(
                title = "Per Wi-Fi / mobile setting (more battery use)",
                description = "Control Wi-Fi and mobile data independently per app. Watches network transitions and rebuilds the local VPN when switching.",
                selected = selectedMode == NetworkMode.PER_NETWORK
            ) {
                selectedMode = NetworkMode.PER_NETWORK
                renderStep()
            })

            backButton.visibility = View.VISIBLE
            nextButton.text = "Finish Setup"
        }
    }

    private fun buildOptionCard(title: String, description: String, selected: Boolean, onClick: () -> Unit): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(
                fillHex = if (selected) "#ECFDF3" else "#FFFFFF",
                strokeHex = if (selected) "#2E7D32" else "#CBD5E1",
                radiusDp = 12,
                strokeWidthDp = if (selected) 2 else 1
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            setOnClickListener { onClick() }
        }

        val heading = TextView(this).apply {
            text = (if (selected) "â—  " else "â—‹  ") + title
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (selected) "#1B5E20" else "#0F172A"))
        }

        val desc = TextView(this).apply {
            text = description
            textSize = 13f
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(6), 0, 0)
        }

        card.addView(heading)
        card.addView(desc)
        return card
    }

    private fun onNextClicked() {
        if (currentStep == 1) {
            currentStep = 2
            renderStep()
            return
        }
        prefs.defaultPolicy = selectedPolicy
        prefs.networkMode = selectedMode
        prefs.isOnboardingComplete = true
        setResult(RESULT_OK)
        finish()
    }

    private fun applySystemBarInsets(view: View, basePadPx: Int) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                v.setPadding(basePadPx + bars.left, basePadPx + bars.top, basePadPx + bars.right, basePadPx + bars.bottom)
            }
            insets
        }
    }

    private fun roundedRect(fillHex: String, strokeHex: String?, radiusDp: Int, strokeWidthDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
