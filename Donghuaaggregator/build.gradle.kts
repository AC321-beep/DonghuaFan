plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.lagradost.cloudstream3.gradle")
}

cloudstream {
    description = "Watch Chinese Donghua & Anime with Multi-Sub"
    authors = listOf("AC321-beep")
    status = 1
    tvTypes = listOf("Anime", "Movie", "TvSeries")
    language = "zh"
    version = 2
    iconUrl = "https://www.google.com/s2/favicons?domain=naruldonghua.com&sz=256"
}
