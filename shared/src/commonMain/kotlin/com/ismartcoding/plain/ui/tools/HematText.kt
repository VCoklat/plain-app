package com.ismartcoding.plain.ui.tools

import androidx.compose.ui.text.intl.Locale
import com.ismartcoding.plain.features.screenmirror.ScreenMirrorMode

/**
 * The words of this fork's own switches, in English and Indonesian. They are not among the app's string
 * resources: each of those has to exist in every language of the app, or the build stops.
 */
internal object HematText {
    private fun say(english: String, indonesian: String): String =
        if (Locale.current.language in setOf("in", "id")) indonesian else english

    fun name(mode: ScreenMirrorMode): String = when (mode) {
        ScreenMirrorMode.HD -> "HD"
        ScreenMirrorMode.SMOOTH -> say("Data Saver", "Hemat")
        ScreenMirrorMode.SUPER -> say("Super Data Saver", "Super Hemat")
        ScreenMirrorMode.ULTRA -> say("Ultra Saver", "Ultra Hemat")
    }

    fun about(mode: ScreenMirrorMode): String = when (mode) {
        ScreenMirrorMode.HD -> say("1080p, up to 8 Mbps", "1080p, sampai 8 Mbps")
        ScreenMirrorMode.SMOOTH -> say("540p, about 2 Mbps", "540p, sekitar 2 Mbps")
        ScreenMirrorMode.SUPER -> say("540p, about 1 Mbps. Text may look softer", "540p, sekitar 1 Mbps. Tulisan bisa sedikit lembut")
        ScreenMirrorMode.ULTRA -> say(
            "540p, 15 frames a second, about 0.5 Mbps. For slow networks",
            "540p, 15 gambar per detik, sekitar 0,5 Mbps. Untuk jaringan lambat",
        )
    }

    val quality get() = say("Quality", "Kualitas")
    val fps get() = say("Screen sharing frame rate", "Jumlah gambar per detik")
    val fpsDescription get() = say("Fewer frames use less battery and data", "Makin sedikit makin hemat baterai dan data")
    val fpsAutomatic get() = say("Automatic", "Otomatis")
    val fpsInput get() = say("Type 5 to 60, or leave empty for automatic", "Isi 5 sampai 60, atau kosongkan untuk otomatis")
    val superSaver get() = say("Always Super Data Saver", "Selalu Super Hemat")
    val superSaverDescription get() = say(
        "Whoever views this phone gets 540p at about 1 Mbps",
        "Siapa pun yang melihat HP ini mendapat 540p, sekitar 1 Mbps",
    )
    val ultra get() = say("Always Ultra Saver", "Selalu Ultra Hemat")
    val ultraDescription get() = say(
        "540p, 15 frames a second, about 0.5 Mbps. With Shizuku also without animations on this phone",
        "540p, 15 gambar per detik, sekitar 0,5 Mbps. Dengan Shizuku, animasi HP ini juga dimatikan",
    )
    val screenOff get() = say("Turn screen off while sharing", "Matikan layar saat dibagikan")
    val screenOffDescription get() = say(
        "Needs Shizuku. Press power twice to get the screen back",
        "Perlu Shizuku. Tekan tombol daya dua kali untuk menyalakan layar lagi",
    )
    val followMotion get() = say("Smaller picture while the screen moves", "Gambar lebih kecil saat layar bergerak")
    val followMotionDescription get() = say(
        "Less heat while scrolling or playing video; full size again when still",
        "Tidak cepat panas saat menggulir atau memutar video; kembali tajam saat diam",
    )
    val restDiscovery get() = say("Rest discovery in the background", "Istirahatkan penemuan perangkat")
    val restDiscoveryDescription get() = say(
        "Saves battery on Wi-Fi. While the app is off the screen, other devices may not find this phone",
        "Hemat baterai saat memakai Wi-Fi. Selama aplikasi tidak di layar, HP ini bisa sulit ditemukan perangkat lain",
    )
    val pinch get() = say("Zoom with two fingers", "Zoom dengan dua jari")
    val pinchDescription get() = say(
        "Works when this phone is controlled through Shizuku. Accessibility knows only one finger",
        "Bisa jika HP ini dikendalikan lewat Shizuku. Lewat aksesibilitas hanya satu jari",
    )
    val dim get() = say("Dim this screen", "Redupkan layar ini")
    val undim get() = say("Normal brightness", "Kecerahan biasa")
}
