import java.io.File

version = 1

cloudstream {
    description = "Stream documentaries, docuseries, and educational films with subtitles from I Have No TV"
    authors = listOf("deepu2135")
    status = 1
    tvTypes = listOf("Documentary", "TvSeries")
    requiresResources = false
    language = "en"
    iconUrl = "https://ihavenotv.com/img/rocket32.png"
}

android {
    namespace = "com.ihavenotv"
    defaultConfig {
        consumerProguardFiles("proguard-rules.pro")
    }
}

afterEvaluate {
    tasks.findByName("make")?.apply {
        doLast {
            val cs3File = file("build/IHaveNoTV.cs3")
            if (cs3File.exists()) {
                val rootBuildsFile = rootProject.file("builds/${cs3File.name}")
                rootBuildsFile.parentFile.mkdirs()
                cs3File.copyTo(rootBuildsFile, overwrite = true)
                println("Updated cs3 file successfully copied to root builds: ${rootBuildsFile.absolutePath}")
            }
        }
    }
}
