package com.spaceview.data.gallery

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** 2026-12-01 audit item 9: the save tokens in SharedPreferences (Robolectric). */
@RunWith(AndroidJUnit4::class)
class SaveTokenStoreTest {
    @Test
    fun keepsTheNewestTokensAndForgetsThemAll() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("save_tokens_test", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = PrefsSaveTokenStore(prefs, keep = 3)
        for (i in 1..5) store.put("t$i", i.toLong(), 1_000L + i)
        assertNull("oldest dropped", store.get("t1"))
        assertNull(store.get("t2"))
        assertEquals(SavedRef(3, 1_003), store.get("t3"))
        assertEquals(SavedRef(5, 1_005), store.get("t5"))
        // Writing the same token again replaces it and drops nothing else.
        store.put("t5", 9, 2_000)
        assertEquals(SavedRef(9, 2_000), store.get("t5"))
        assertEquals(SavedRef(3, 1_003), store.get("t3"))
        store.clear()
        assertNull(store.get("t5"))
        assertNull(PrefsSaveTokenStore.parse("x:1"))
        assertNull(PrefsSaveTokenStore.parse("1:2:3"))
        assertEquals(SavedRef(1, 2), PrefsSaveTokenStore.parse("1:2"))
    }
}
