package com.noyclic.xrclientprobe

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class ProbeActivity : Activity() {
    internal var serviceReportText: String = ""
        private set

    internal var loaderReportText: String = ""
        private set

    internal var combinedReportText: String = ""
        private set

    internal var assessmentJsonText: String = ""
        private set

    internal var historyComparisonText: String = ""
        private set

    internal var foregroundProbeRuns: Int = 0
        private set

    private lateinit var reportView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(14, 17, 23))
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 8, 12, 8)
        }
        actions.addView(Button(this).apply {
            text = "COPY REPORT"
            setOnClickListener { copyTextReport() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(Button(this).apply {
            text = "SHARE JSON"
            setOnClickListener { shareJsonReport() }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        reportView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(14, 17, 23))
            setPadding(24, 16, 24, 24)
            gravity = Gravity.TOP
            setTextIsSelectable(true)
        }
        root.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(reportView)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        foregroundProbeRuns++
        refreshReports()
    }

    private fun refreshReports() {
        serviceReportText = ExternalRuntimeClientProbe.inspect(this).toDisplayText()
        loaderReportText = buildString {
            appendLine("activity_foreground_probe_run=$foregroundProbeRuns")
            append(OpenXrLoaderProbe.inspect(this@ProbeActivity))
        }
        val assessment = ExternalOpenXrCompatibilityAssessment.analyze(
            serviceReport = serviceReportText,
            loaderReport = loaderReportText
        )
        assessmentJsonText = assessment.toJson()

        // Keep only compact stage verdicts in app-private storage. Raw reports,
        // input samples, camera data and native paths are never persisted here.
        val historyStore = ExternalOpenXrAssessmentHistory.Store(this)
        val currentSnapshot = ExternalOpenXrAssessmentHistory.snapshot(
            assessment = assessment,
            timestampMillis = System.currentTimeMillis()
        )
        val previousSnapshot = historyStore.latest()
        historyComparisonText = previousSnapshot?.let {
            ExternalOpenXrAssessmentHistory.compare(it, currentSnapshot).toDisplayText()
        } ?: "PREVIOUS RUN COMPARISON\nNo earlier compatibility assessment is stored on this device."
        val historySaved = historyStore.append(currentSnapshot)

        combinedReportText = buildString {
            appendLine("=== External OpenXR compatibility assessment ===")
            appendLine(assessment.toDisplayText())
            appendLine()
            appendLine(historyComparisonText)
            if (!historySaved) appendLine("history_save=FAILED; current report remains available")
            appendLine()
            appendLine("=== Android service and RuntimeBroker visibility ===")
            appendLine(serviceReportText)
            appendLine()
            appendLine("=== Official Khronos OpenXR loader ===")
            append(loaderReportText)
        }
        reportView.text = combinedReportText
    }

    private fun copyTextReport() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("EndXR OpenXR diagnostic report", combinedReportText))
        Toast.makeText(this, "OpenXR report copied", Toast.LENGTH_SHORT).show()
    }

    private fun shareJsonReport() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, "EndXR external OpenXR compatibility assessment")
            putExtra(Intent.EXTRA_TEXT, assessmentJsonText)
        }
        startActivity(Intent.createChooser(send, "Share OpenXR assessment"))
    }
}
