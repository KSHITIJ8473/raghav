version = 1

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}

cloudstream {
    language = "hi"
    description = "movies and series in hindi and english"
    authors = listOf("KSHITIJ8473")

    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries"
    )
    iconUrl = "https://hdhub4u.hot/hdhub4ulogo.webp"
}
