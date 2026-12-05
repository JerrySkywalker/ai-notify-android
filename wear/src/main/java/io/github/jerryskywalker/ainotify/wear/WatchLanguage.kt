package io.github.jerryskywalker.ainotify.wear

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.core.content.edit

internal enum class WatchLanguage(val tag: String, @get:StringRes val label: Int) {
    SYSTEM("", R.string.wear_follow_system),
    ENGLISH("en", R.string.wear_language_english),
    CHINESE("zh-CN", R.string.wear_language_chinese);

    companion object {
        private const val PREFERENCES = "wear-appearance"
        private const val KEY = "language"

        fun current(context: Context): WatchLanguage {
            val tag = if (Build.VERSION.SDK_INT >= 33) {
                context.getSystemService(LocaleManager::class.java).applicationLocales[0]?.toLanguageTag()
            } else {
                context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null)
            }
            return entries.firstOrNull { it.tag == tag } ?: SYSTEM
        }

        fun apply(activity: Activity, choice: WatchLanguage) {
            if (current(activity) == choice) return
            if (Build.VERSION.SDK_INT >= 33) {
                activity.getSystemService(LocaleManager::class.java).applicationLocales =
                    LocaleList.forLanguageTags(choice.tag)
            } else {
                activity.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit {
                    putString(KEY, choice.tag)
                }
                activity.recreate()
            }
        }

        fun localized(context: Context): Context {
            if (Build.VERSION.SDK_INT >= 33) return context
            val choice = current(context)
            if (choice == SYSTEM) return context
            val configuration = Configuration(context.resources.configuration)
            configuration.setLocales(LocaleList.forLanguageTags(choice.tag))
            return context.createConfigurationContext(configuration)
        }
    }
}
