android {
    namespace = "com.anonimo00.animeonline"
    // Codigo comun a todos los proveedores (reproductor EMBED69, vimeos, Anubis...).
    sourceSets["main"].java.srcDir("../shared/src/main/kotlin")
}

cloudstream {
    description = "Animes en espanol latino desde veranime.ninja y animeonline.one"
    authors = listOf("Anonimo-00")
    status = 1
    tvTypes = listOf(
        "Anime",
    )
    language = "es"
    iconUrl = "https://www.veranime.ninja/wp-content/uploads/2026/03/cropped-cropped-485dd3a5-d9ff-4223-a66c-26688335c706-scaled-1-1-192x192.png"
}



