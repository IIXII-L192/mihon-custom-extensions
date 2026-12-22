import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Meitua.top"
    versionCode = 9
    contentWarning = ContentWarning.NSFW

    source {
        lang = "all"
        baseUrl = "https://7a.meitu1.mom"
    }
}
