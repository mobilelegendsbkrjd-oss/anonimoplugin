android {
    namespace = "com.anonimo00.pelisplushd"
    // Codigo comun a todos los proveedores (reproductor EMBED69, Anubis...).
    sourceSets["main"].java.srcDir("../shared/src/main/kotlin")
}

cloudstream {
    description = "Peliculas, series y animes en espanol latino desde pelisplushd1.ws"
    authors = listOf("Anonimo-00")
    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
    )
    language = "es"
    iconUrl = "https://s.pelisplushd1.ws/plusdes/static/favicon/apple-touch-icon.png?v=3"
}



