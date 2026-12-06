import java.io.File

version = 1

cloudstream {
    description = "Stream documentaries, docuseries, and 3D films with subtitles from Documentary Area"
    authors = listOf("deepu2135")
    status = 1
    tvTypes = listOf("Documentary", "TvSeries")
    requiresResources = false
    language = "en"
    iconUrl = "https://www.documentaryarea.com/Favicons/apple-icon-180x180.png"
}

android {
    namespace = "com.documentaryarea"
    defaultConfig {
        consumerProguardFiles("proguard-rules.pro")
    }
}

afterEvaluate {
    tasks.findByName("make")?.apply {
        doLast {
            val cs3File = file("build/DocumentaryArea.cs3")
            if (cs3File.exists()) {
                val rootBuildsFile = rootProject.file("builds/${cs3File.name}")
                rootBuildsFile.parentFile.mkdirs()
                cs3File.copyTo(rootBuildsFile, overwrite = true)
                println("Updated cs3 file successfully copied to root builds: ${rootBuildsFile.absolutePath}")
            }
        }
    }
}
