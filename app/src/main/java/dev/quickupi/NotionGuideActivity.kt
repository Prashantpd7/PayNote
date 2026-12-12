package dev.quickupi

import android.app.Activity
import android.os.Bundle
import android.widget.ImageButton

/** Step by step help for making a Notion API key. */
class NotionGuideActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_notion_guide)
        findViewById<ImageButton>(R.id.guideBack).setOnClickListener { finish() }
    }
}
