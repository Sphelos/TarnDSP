object AndroidConfig {
    var minSdk = 29

    const val compileSdk = 35
    const val targetSdk = 34

    const val versionName = "0.5.0"
    const val versionCode = 55

    const val kotlinVersion = "2.1.0"
    const val kspVersion = "2.1.0-1.0.29"
    const val shizukuVersion = "13.1.5"
    const val rikkaRefineVersion = "4.3.0"

    // Set to "owner/repo" once published on GitHub (or override via -PgithubUpdateRepo=owner/repo)
    const val githubUpdateRepo = "Sphelos/TarnDSP"
    const val crashReportUrl = "https://tarndsp-crash.sphelos.workers.dev/v1/crash"
}
