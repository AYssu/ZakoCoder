package dev.zakocoder.app

import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Cancel after the durable registry write, before UI state publication. */
class ProjectDeletionDeviceTest {
    @Test(timeout = 60000) fun cancellationAtMetadataCommitFinishesDeletionAndPublishesState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AiDeviceTest.Fixture(context).use { f ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pause = AtomicBoolean(false)
            val names = mutableSetOf<String>()
            val wrapper = object : ContextWrapper(context) {
                override fun getFilesDir() = File(f.root, "files").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(f.root, "private").apply { mkdirs() }
                override fun getCacheDir() = File(f.root, "cache").apply { mkdirs() }
                override fun stopService(service: android.content.Intent) = false
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                    val key = f.token + "-" + name
                    synchronized(names) { names += key }
                    val original = super.getSharedPreferences(key, mode)
                    if (name != "projects") return original
                    return object : SharedPreferences by original {
                        override fun edit(): SharedPreferences.Editor {
                            val editor = original.edit()
                            return object : SharedPreferences.Editor by editor {
                                override fun apply() {
                                    if (pause.compareAndSet(true, false)) {
                                        entered.countDown()
                                        check(release.await(20, TimeUnit.SECONDS)) { "Timed out waiting for cancellation" }
                                    }
                                    editor.apply()
                                }
                            }
                        }
                    }
                }
            }
            val wb = withContext(Dispatchers.Main) { Workbench(wrapper, f.transport, f.config, aiHistory = f.history) }
            suspend fun await(condition: () -> Boolean) = withTimeout(20000) { while (!condition()) delay(20) }
            try {
                await { !wb.state.value.loading && !wb.state.value.busy && !wb.ai.state.value.permissionsLoading }
                withContext(Dispatchers.Main) { wb.create("delete-cancellation-fixture") }
                await { !wb.state.value.busy && wb.state.value.projects.size == 1 && !wb.ai.state.value.permissionsLoading }
                val id = wb.state.value.projects.single().id
                val directory = withContext(Dispatchers.IO) { wb.projects.directory(id) }
                File(directory, "fixture.txt").writeText("test-owned content")
                pause.set(true)
                withContext(Dispatchers.Main) { wb.removeProject(id) }
                assertTrue(withContext(Dispatchers.IO) { entered.await(20, TimeUnit.SECONDS) })
                withContext(Dispatchers.Main) { wb.stopAll() }
                release.countDown()
                await { !wb.state.value.busy }
                assertFalse(wb.state.value.projects.any { it.id == id })
                assertNotEquals(id, wb.state.value.selectedId)
                withContext(Dispatchers.IO) {
                    assertFalse(wb.projects.load().any { it.id == id })
                    assertFalse(directory.exists())
                    assertTrue(directory.parentFile!!.listFiles().orEmpty().none { it.name.startsWith("$id.deleting-") })
                }
            } finally {
                release.countDown()
                withContext(Dispatchers.Main) { wb.stopAll() }
                synchronized(names) { names.toList() }.forEach { context.getSharedPreferences(it, 0).edit().clear().commit() }
            }
        }
    }
}
