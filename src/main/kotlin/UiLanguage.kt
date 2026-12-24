package ru.gureev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalAppLanguage = staticCompositionLocalOf { AppLanguage.RUSSIAN }

@Composable
internal fun tr(russian: String, english: String): String = LocalAppLanguage.current.text(russian, english)
