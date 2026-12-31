version = 19

android {
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("com.google.android.material:material:1.12.0")
}

cloudstream {
    language = "en"
    description = "Multimovies - Movies, TV Shows & Anime"
    authors = listOf("raghav,phisher,csksy")
    status = 1
    tvTypes = listOf("Movie", "TvSeries", "Anime")
    iconUrl = "https://m1.multimovies.living/assets/img/brand/logo-20261218-043311-0e38c2.webp"
}
