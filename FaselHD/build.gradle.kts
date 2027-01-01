version = 12

cloudstream {
    description = "FaselHD - أفلام ومسلسلات وأنمي مترجم (faselhd.cc)"
    authors = listOf("dexteromgen-rgb")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "Anime",
        "AsianDrama"
    )

    iconUrl = "https://www.google.com/s2/favicons?domain=faselhd.cc&sz=%size%"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")
}
