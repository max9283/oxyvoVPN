package com.example.vlessvpn

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Переключатель: все серверы / против белых списков / против чёрных списков. */
/** Категории серверов убраны: используется только ваша подписка. */
@Composable
fun CategoryChips(vm: MainViewModel, modifier: Modifier = Modifier) {}

fun categoryHint(cat: Int): String = ""
