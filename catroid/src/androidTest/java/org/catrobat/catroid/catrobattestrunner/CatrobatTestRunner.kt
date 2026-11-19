/*
 * Catroid: An on-device visual programming system for Android devices
 * Copyright (C) 2010-2026 The Catrobat Team
 * (<http://developer.catrobat.org/credits>)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * An additional term exception under section 7 of the GNU Affero
 * General Public License, version 3, is available at
 * http://developer.catrobat.org/license_additional_term
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.catrobat.catroid.catrobattestrunner

import android.app.Instrumentation.ActivityResult
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.ActivityTestRule
import org.junit.Assert
import org.catrobat.catroid.TrustedDomainManager
import org.catrobat.catroid.common.Constants
import org.catrobat.catroid.common.FlavoredConstants
import org.catrobat.catroid.io.StorageOperations
import org.catrobat.catroid.io.asynctask.loadProject
import org.catrobat.catroid.io.asynctask.unzipAndImportProjects
import org.catrobat.catroid.nfc.NfcHandler
import org.catrobat.catroid.stage.StageActivity
import org.catrobat.catroid.stage.TestResult
import org.catrobat.catroid.test.utils.TestUtils
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.io.IOException
import java.util.ArrayList

@RunWith(Parameterized::class)
class CatrobatTestRunner {
    var retries = 5

    @Rule
    @JvmField
    var baseActivityTestRule = ActivityTestRule(
        StageActivity::class.java, true, false
    )

    @JvmField
    @Parameterized.Parameter
    var assetPath: String = ""

    @JvmField
    @Parameterized.Parameter(1)
    var assetName: String = ""

    companion object {
        private const val TAG = "CatrobatTestRunner"
        private const val TEST_ASSETS_ROOT = "catrobatTests"
        private const val TIMEOUT = 10_000
        private const val POLL_INTERVAL_MILLIS = 10L
        private const val DEFAULT_TIMEOUT = 10_000
        private const val MIN_TIMEOUT = 1_000
        private const val MAX_TIMEOUT = 120_000

        /**
         * Optional instrumentation argument with a comma separated list of
         * domains that are trusted before a CLT runs, e.g.:
         *   -e cltTrustDomains=netflix.com,127.0.0.1
         *
         * Without the argument nothing is added.
         */
        private const val CLT_TRUST_DOMAINS_ARGUMENT = "cltTrustDomains"

        /**
         * Optional instrumentation argument with a comma separated list of
         * runtime permissions to grant to the app under test before each run,
         * e.g.:
         *   -e cltGrantPermissions=CAMERA,RECORD_AUDIO
         *
         * Short names are expanded to android.permission.<NAME>.
         * Without the argument nothing is granted.
         */
        private const val CLT_GRANT_PERMISSIONS_ARGUMENT = "cltGrantPermissions"

        /**
         * Optional instrumentation argument that restarts the NFC stack before
         * every run, e.g.:
         *   -e cltResetNfc=true
         *
         * The station needs it: after a while the phone stops running NFC
         * discovery and never sees the emulated tag again, without any error.
         * Restarting the stack makes it discover the tag of the next test.
         */
        private const val CLT_RESET_NFC_ARGUMENT = "cltResetNfc"

        /** Project XML markers that mean the CLT talks to an NFC tag. */
        private val NFC_MARKERS = listOf("NfcTagBrick", "WhenNfcBrick", "NFC_TAG")

        private const val CLT_FILTER_ARGUMENT = "cltFilter"
        private const val CLT_ROOT_ARGUMENT = "cltRoot"

        /**
         * Timeout for one test run in milliseconds, e.g.:
         *   -e cltTimeout=30000
         *
         * Physical devices are slower than the CI emulator, so the default
         * of 10 s is too tight for some tests there.
         */
        private const val CLT_TIMEOUT_ARGUMENT = "cltTimeout"

        private const val DEFAULT_CLT_ROOT = TEST_ASSETS_ROOT

        @JvmStatic
        @Parameterized.Parameters(name = "{0} - {1}")
        @Throws(IOException::class)
        fun data(): Iterable<Array<Any>> {
            val arguments = InstrumentationRegistry.getArguments()
            val root = arguments.getString(CLT_ROOT_ARGUMENT)
                ?.takeIf { it.isNotBlank() }
                ?: DEFAULT_CLT_ROOT

            val assets = getCatrobatAssetsFromPath(root)
            val filter = arguments.getString(CLT_FILTER_ARGUMENT).orEmpty()

            if (filter.isEmpty()) {
                return assets
            }
            return assets.filter { entry ->
                "${entry[0]}/${entry[1]}".contains(filter, ignoreCase = true)
            }
        }

        @Throws(IOException::class)
        private fun getCatrobatAssetsFromPath(path: String): List<Array<Any>> {
            val parameters: MutableList<Array<Any>> = ArrayList()
            val assets = InstrumentationRegistry.getInstrumentation().context.assets.list(path)
            if (null == assets) {
                Assert.fail("Could not load assets")
                return parameters
            }
            for (asset in assets) {
                if (asset.endsWith(Constants.CATROBAT_EXTENSION)) {
                    parameters.add(arrayOf(path, asset))
                } else {
                    parameters.addAll(getCatrobatAssetsFromPath("$path/$asset"))
                }
            }
            return parameters
        }
    }

    @Before
    @Throws(Exception::class)
    fun setUp() {
        applyTrustedDomains()
        grantPermissions()

        val projectName = assetName.replace(Constants.CATROBAT_EXTENSION, "")
        TestUtils.deleteProjects(projectName)
        FlavoredConstants.DEFAULT_ROOT_DIRECTORY.mkdir()
        Constants.CACHE_DIRECTORY.mkdir()
        val inputStream = InstrumentationRegistry.getInstrumentation().context.assets
            .open("$assetPath/$assetName")
        val projectArchive = StorageOperations
            .copyStreamToDir(inputStream, Constants.CACHE_DIRECTORY, assetName)
        Assert.assertTrue(unzipAndImportProjects(arrayOf(projectArchive)))
        val projectDir = File(FlavoredConstants.DEFAULT_ROOT_DIRECTORY, projectName)
        Assert.assertTrue(
            loadProject(projectDir, ApplicationProvider.getApplicationContext())
        )

        // Only CLTs that touch NFC need the stack reset; it costs a few
        // seconds and would slow down every other test for nothing.
        if (projectUsesNfc(projectDir)) {
            resetNfc()
        }
    }

    /**
     * The project XML names the NFC bricks and sensor values explicitly. Every
     * project has an (empty) nfcTagList element, so matching that would turn
     * the reset on for all of them.
     */
    private fun projectUsesNfc(projectDir: File): Boolean {
        val code = File(projectDir, "code.xml")
        if (!code.isFile) {
            return false
        }
        val xml = code.readText()
        return NFC_MARKERS.any { xml.contains(it) }
    }

    private fun resetNfc() {
        val requested = InstrumentationRegistry.getArguments()
            .getString(CLT_RESET_NFC_ARGUMENT)
            .toBoolean()
        if (!requested) {
            return
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        runShell(automation, "svc nfc disable")
        Thread.sleep(700)
        runShell(automation, "svc nfc enable")

        // Catroid opens the NFC settings when the adapter is off at stage
        // start, and the stage then never becomes ready. Wait for the adapter
        // and fail loudly instead of running into that dialog.
        val deadline = System.currentTimeMillis() + 8000
        while (System.currentTimeMillis() < deadline) {
            if (nfcEnabled(automation)) {
                break
            }
            Thread.sleep(200)
        }
        if (!nfcEnabled(automation)) {
            Assert.fail("NFC did not come back after the reset - enable it on the phone")
        }

        // The sensor values are static and survive between the CLTs of one
        // instrumentation run, so a test would see the previous tag.
        NfcHandler.setLastNfcTagId("0x0")
        NfcHandler.setLastNfcTagMessage("")
    }

    /** Runs a shell command and returns its output once it has finished. */
    private fun runShell(automation: UiAutomation, command: String): String =
        automation.executeShellCommand(command).use { descriptor ->
            String(ParcelFileDescriptor.AutoCloseInputStream(descriptor).readBytes())
        }

    /** The NFC service reports "mState=on" while the adapter is enabled. */
    private fun nfcEnabled(automation: UiAutomation): Boolean =
        runShell(automation, "dumpsys nfc").contains("mState=on")

    private fun grantPermissions() {
        val permissions = InstrumentationRegistry.getArguments()
            .getString(CLT_GRANT_PERMISSIONS_ARGUMENT)
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (permissions.isEmpty()) {
            return
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName

        permissions.forEach { raw ->
            val permission = if (raw.contains('.')) raw else "android.permission.$raw"
            try {
                instrumentation.uiAutomation.grantRuntimePermission(packageName, permission)
                Log.i("CatrobatTestRunner", "granted $permission for $packageName")
            } catch (exception: Exception) {
                Assert.fail("Could not grant $permission: ${exception.message}")
            }
        }
    }

    private fun applyTrustedDomains() {
        val domains = InstrumentationRegistry.getArguments()
            .getString(CLT_TRUST_DOMAINS_ARGUMENT)
            .orEmpty()

        domains.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { TrustedDomainManager.addToUserTrustList(it) }
    }

    @After
    @Throws(IOException::class)
    fun tearDown() {
        Assert.assertTrue(
            "The stage was not destroyed within ${TIMEOUT}ms, so its files are kept",
            finishRunningStage()
        )
        StorageOperations.deleteDir(Constants.CACHE_DIRECTORY)
        TestUtils.deleteProjects(assetName.replace(Constants.CATROBAT_EXTENSION, ""))
    }

    /**
     * A CLT that runs into its timeout leaves its stage running. The stage is finished here, and
     * the project is deleted only after Android has destroyed the stage, so the stage neither runs
     * on while its files are deleted nor overlaps with the stage of the next CLT. Based on the
     * proof of concept by Lukas Gauglhofer.
     *
     * @return false if the stage still exists after [TIMEOUT]
     */
    private fun finishRunningStage(): Boolean {
        val stage: StageActivity = baseActivityTestRule.activity ?: return true
        if (isDestroyed(stage)) {
            return true
        }
        Log.i(TAG, "Finishing the stage that is still running")
        InstrumentationRegistry.getInstrumentation().runOnMainSync { stage.finish() }
        val destroyed = waitUntilDestroyed(stage)
        if (destroyed) {
            Log.i(TAG, "The stage is destroyed")
        }
        return destroyed
    }

    private fun waitUntilDestroyed(stage: StageActivity): Boolean {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        while (!isDestroyed(stage)) {
            if (SystemClock.uptimeMillis() >= deadline) {
                return false
            }
            SystemClock.sleep(POLL_INTERVAL_MILLIS)
        }
        return true
    }

    /**
     * Activity.isDestroyed() turns true before onDestroy() runs. Asked on the main thread, it is
     * true only after onDestroy() has finished.
     */
    private fun isDestroyed(stage: StageActivity): Boolean {
        var destroyed = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync { destroyed = stage.isDestroyed }
        return destroyed
    }

    @Test
    @Throws(InterruptedException::class)
    fun run() {
        var result: ActivityResult? = null
        val messages = StringBuilder()

        for (runNr in 1..retries) {
            baseActivityTestRule.launchActivity(null)
            waitForReady()
            result = baseActivityTestRule.activityResult
            if (result?.resultCode == TestResult.STAGE_ACTIVITY_TEST_SUCCESS) {
                break
            }
            messages.append("Testrun Nr.: $runNr\n")
            messages.append(result?.resultData?.getStringExtra(TestResult.TEST_RESULT_MESSAGE))
            messages.append("\n\n")
            if (runNr != retries) {
                restart()
            }
        }

        if (result?.resultCode != TestResult.STAGE_ACTIVITY_TEST_SUCCESS) {
            Assert.fail(messages.toString())
        }
    }

    private fun restart() {
        try {
            tearDown()
            setUp()
        } catch (e: Exception) {
            Assert.fail(e.message)
        }
    }

    @Throws(InterruptedException::class)
    private fun waitForReady() {
        val timeout = timeoutMillis()
        val intervalMillis = 10
        var waitedFor = 0
        while (waitedFor < timeout) {
            if (baseActivityTestRule.activity.isDestroyed) {
                return
            }
            Thread.sleep(intervalMillis.toLong())
            waitedFor += intervalMillis
        }
        Assert.fail(
            """
            Timeout after ${timeout}ms
            Test never got into ready state - is the AssertEqualsBrick reached?
            
            """.trimIndent()
        )
    }

    private fun timeoutMillis(): Int {
        val raw = InstrumentationRegistry.getArguments()
            .getString(CLT_TIMEOUT_ARGUMENT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return DEFAULT_TIMEOUT

        return raw.toIntOrNull()?.coerceIn(MIN_TIMEOUT, MAX_TIMEOUT) ?: DEFAULT_TIMEOUT
    }
}
