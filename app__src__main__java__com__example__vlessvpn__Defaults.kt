package com.example.vlessvpn

class Src(val url: String, val cat: Int, val mirrors: List<String> = emptyList())

/** Встроенные публичные списки серверов (GitHub). Приложение само их загружает и проверяет. */
object Defaults {
    const val CAT_WL = 1   // против белых списков (Б.С.)
    const val CAT_BL = 2   // против чёрных списков (Ч.С.) — обычный обход блокировок

    private const val IG = "https://raw.githubusercontent.com/igareck/vpn-configs-for-russia/main/"
    private const val BARRY = "https://raw.githubusercontent.com/barry-far/V2ray-config/main/"
    private const val EPO = "https://raw.githubusercontent.com/Epodonios/v2ray-configs/refs/heads/main/"

    const val CAT_OWN = 3  // свои серверы (подписка пользователя)

    /** Встроенных публичных списков больше нет — только ваша подписка. */
    val REMOTE_SOURCES: List<String> = emptyList()
    val SOURCES: List<Src> = emptyList()

    const val MAX_PER_CAT = 1500   // сколько серверов каждой категории проверять пингом
    const val KEEP_PER_CAT = 150   // сколько лучших оставить в каждой категории
    const val SCAN_BATCH = 12      // сколько серверов сканировать за раз
    const val SCAN_MAX_BATCHES = 5 // максимум пачек при автоподключении
}
