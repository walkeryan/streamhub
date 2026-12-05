plugins {
    id("streamhub.android.feature")
}

android {
    // Robolectric renders the browsing screens for focus tests and screenshots (BrowseScreenshotTest).
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(project(":core:player"))
    implementation(libs.androidx.palette)
    implementation(libs.metrics.performance)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// Screenshots are written only when asked for: -Pstreamhub.screenshots=<dir>
// (-Pstreamhub.screenshotArt=<dir> puts real art from there behind them).
tasks.withType<Test>().configureEach {
    systemProperty("streamhub.screenshots", providers.gradleProperty("streamhub.screenshots").getOrElse(""))
    systemProperty("streamhub.screenshotArt", providers.gradleProperty("streamhub.screenshotArt").getOrElse(""))
}
