package com.kellvyn.assistant

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kellvyn.assistant.workspace.LocalAndroidCompiler
import com.kellvyn.assistant.workspace.LocalApkBuildResult
import com.kellvyn.assistant.workspace.LocalProjectBuilder
import com.kellvyn.assistant.workspace.ProjectFileInput
import com.kellvyn.assistant.workspace.ProjectWorkspaceStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class KellvynLocalAndroidCompilerInstrumentedTest {
    @Test
    fun compilerGateThenBuildsSignsAndPublishesGeneratedJavaProject() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val toolchainDirectory = File(context.filesDir, "kellvyn_toolchain/android-35")
        val platform = File(toolchainDirectory, "android.jar")
        val coreModules = File(toolchainDirectory, "core-for-system-modules.jar")
        val preloadedPlatform = File("/data/local/tmp/kn004-android-35.jar")
        val preloadedCoreModules = File("/data/local/tmp/kn004-core-for-system-modules.jar")
        assertTrue("The workflow must push the verified Android 35 platform jar to the emulator.",
            preloadedPlatform.isFile && preloadedPlatform.length() > 20_000_000L)
        assertTrue("The workflow must push Android core-for-system-modules.jar (Java lambda stubs).",
            preloadedCoreModules.isFile && preloadedCoreModules.length() > 500_000L)
        assertTrue("Could not prepare the app-private toolchain directory.",
            toolchainDirectory.mkdirs() || toolchainDirectory.isDirectory)
        preloadedPlatform.copyTo(platform, overwrite = true)
        preloadedCoreModules.copyTo(coreModules, overwrite = true)
        assertTrue("The Android 35 platform jar was not copied into context.filesDir.",
            platform.isFile && platform.length() == preloadedPlatform.length())
        assertTrue("The core system modules jar was not copied into context.filesDir.",
            coreModules.isFile && coreModules.length() == preloadedCoreModules.length())
        ZipFile(coreModules).use { zip ->
            assertTrue("core-for-system-modules.jar must include LambdaMetafactory stubs.",
                zip.getEntry("java/lang/invoke/LambdaMetafactory.class") != null)
        }

        val preferences = context.getSharedPreferences("kellvyn_local_builder", Context.MODE_PRIVATE)
        preferences.edit().remove("android_sdk_license_accepted").commit()

        val files = projectFiles()
        val workspace = ProjectWorkspaceStore(context)
        val gateProject = workspace.createProject(
            name = "KN compiler license gate fixture",
            description = "Verifies that the local compiler requires explicit SDK license acceptance.",
            files = files
        )
        val gateCompiler = LocalAndroidCompiler(context, workspace)
        assertTrue(gateCompiler.build(gateProject.id) is LocalApkBuildResult.LicenseRequired)

        // Isolated CI fixture only. The workflow installs the platform through sdkmanager,
        // whose SDK license is accepted on the runner. This does not modify a user's device.
        gateCompiler.acceptSdkLicense()

        val prompt = "Crie um aplicativo Android nativo e gere APK funcional chamado \"KN Smoke\"."
        val summary = requireNotNull(
            LocalProjectBuilder(context).compileGeneratedProject(
                prompt = prompt,
                response = responseWithFiles(files),
                onBeforeBuild = {},
                onProgress = {}
            )
        )
        val diagnosticDirectory = requireNotNull(context.getExternalFilesDir("diagnostics"))
        check(diagnosticDirectory.mkdirs() || diagnosticDirectory.isDirectory)
        val diagnosticFile = File(diagnosticDirectory, "kn004-compiler-smoke-diagnostic.txt")
        diagnosticFile.outputStream().use { output ->
            output.write(summary.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(diagnosticFile.length() == summary.toByteArray(Charsets.UTF_8).size.toLong())
        println("KN004_LOCAL_COMPILER_DIAGNOSTIC_FILE=" + diagnosticFile.absolutePath)
        val diagnosticChunks = summary.chunked(2_500)
        diagnosticChunks.forEachIndexed { index, chunk ->
            Log.e(
                "KN004_COMPILER_DIAG",
                "CHUNK=" + index + "/" + diagnosticChunks.size + "\n" + chunk
            )
        }
        assertTrue(
            "Compiler did not report a verified APK. Full compiler diagnostics follow: " + summary,
            summary.contains("APK Android nativo compilado localmente, assinado e verificado.")
        )
        assertTrue(summary.contains("Pacote Android: com.example.app"))
        assertTrue(summary.contains("Arquivo: Downloads/Kellvyn/"))

        val displayName = summary.lineSequence()
            .first { it.startsWith("Arquivo: Downloads/Kellvyn/") }
            .substringAfterLast("/")
        val uri = findDownload(context, displayName)
        val descriptor = requireNotNull(context.contentResolver.openFileDescriptor(uri, "r"))
        descriptor.use {
            assertTrue("Published APK is empty.", it.statSize > 0L)
        }
        println("KN004_COMPILER_SMOKE=PASS")
        println("KN004_GENERATED_APK=Downloads/Kellvyn/" + displayName)
    }

    private fun projectFiles(): List<ProjectFileInput> = listOf(
        ProjectFileInput(
            "settings.gradle.kts",
            """pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
                dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
                rootProject.name = "KNSmoke"
                include(":app")"""
        ),
        ProjectFileInput(
            "build.gradle.kts",
            """plugins { id("com.android.application") version "8.7.3" apply false }"""
        ),
        ProjectFileInput(
            "gradle.properties",
            """org.gradle.parallel=false
                org.gradle.workers.max=2"""
        ),
        ProjectFileInput(
            "app/build.gradle.kts",
            """plugins { id("com.android.application") }
                android {
                    namespace = "com.example.app"
                    compileSdk = 35
                    defaultConfig {
                        applicationId = "com.example.app"
                        minSdk = 26
                        targetSdk = 35
                    }
                }"""
        ),
        ProjectFileInput(
            "app/src/main/AndroidManifest.xml",
            """<manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <application android:label="KN Smoke">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>"""
        ),
        ProjectFileInput(
            "app/src/main/java/com/example/app/MainActivity.java",
            """package com.example.app;
                import android.app.Activity;
                import android.os.Bundle;
                import android.view.Gravity;
                import android.widget.Button;
                import android.widget.LinearLayout;
                import android.widget.TextView;
                public class MainActivity extends Activity {
                    @Override protected void onCreate(Bundle savedInstanceState) {
                        super.onCreate(savedInstanceState);
                        LinearLayout root = new LinearLayout(this);
                        root.setOrientation(LinearLayout.VERTICAL);
                        root.setGravity(Gravity.CENTER);
                        TextView title = new TextView(this);
                        title.setText("KN-004 APK instalado com sucesso");
                        title.setTextSize(22);
                        Button button = new Button(this);
                        button.setText("Testar aplicativo");
                        button.setOnClickListener(view -> title.setText("KN-004 APK funcional"));
                        root.addView(title);
                        root.addView(button);
                        setContentView(root);
                    }
                }"""
        ),
        ProjectFileInput(
            "README.md",
            "KN Smoke is a small native Android Java application used to verify the on-device compiler, APK signing, export, installation, and launch."
        )
    )

    private fun responseWithFiles(files: List<ProjectFileInput>): String =
        files.joinToString(separator = System.lineSeparator() + System.lineSeparator()) { file ->
            val language = when {
                file.path.endsWith(".java") -> "java"
                file.path.endsWith(".xml") -> "xml"
                file.path.endsWith(".md") -> "markdown"
                else -> "kotlin"
            }
            val fence = Char(96).toString().repeat(3)
            listOf("Arquivo: " + file.path, fence + language, file.content, fence)
                .joinToString(System.lineSeparator())
        }

    private fun findDownload(context: Context, displayName: String): Uri {
        val cursor = context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            MediaStore.MediaColumns.DISPLAY_NAME + " = ?",
            arrayOf(displayName),
            null
        )
        cursor.use { rows ->
            val result = requireNotNull(rows)
            assertTrue("Expected APK in Downloads/Kellvyn: " + displayName, result.moveToFirst())
            return Uri.withAppendedPath(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                result.getLong(result.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)).toString()
            )
        }
    }
}
