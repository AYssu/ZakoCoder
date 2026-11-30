package dev.zakocoder.app

/** Simulates the single-document result grant; production code gets no tree or MANAGE_DOCUMENTS access. */
internal fun createTransferDocument(token: String, name: String): android.net.Uri {
    val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
    val authority = instrumentation.context.packageName + ".transfer-control"
    val result = instrumentation.targetContext.contentResolver.call(android.net.Uri.parse("content://$authority"),
        "create-transfer-fixture", token, android.os.Bundle().apply { putString("name", name) })
    check(instrumentation.targetContext.checkSelfPermission("android.permission.MANAGE_DOCUMENTS") !=
        android.content.pm.PackageManager.PERMISSION_GRANTED)
    @Suppress("DEPRECATION")
    return requireNotNull(result?.getParcelable<android.net.Uri>("uri"))
}

