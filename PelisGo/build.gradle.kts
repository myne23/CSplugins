dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.1")
}

version = 12

cloudstream {
    description = "PelisGO - Películas y Series en Español Latino"
    authors = listOf("byayzen")

    status = 1

    tvTypes = listOf(
        "Movie",
        "TvSeries"
    )

    requiresResources = false
    language = "es"

    iconUrl = "https://pelisgo.online/icon.svg"
}
