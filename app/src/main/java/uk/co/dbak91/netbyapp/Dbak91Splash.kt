package uk.co.dbak91.netbyapp

import android.app.Activity
import android.view.ContextThemeWrapper
import uk.co.dbak91.netbyapp.R

internal object Dbak91Splash {
    fun restoreTheme(activity: Activity) {
        activity.setTheme(R.style.dbak91_original_theme)
    }

    fun restoreBackground(activity: Activity) {
        val context = ContextThemeWrapper(activity.applicationContext, R.style.dbak91_original_theme)
        val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        try {
            activity.window.setBackgroundDrawable(attributes.getDrawable(0))
        } finally {
            attributes.recycle()
        }
    }
}
