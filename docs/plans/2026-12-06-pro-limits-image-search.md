# Pro Limits, Visual Search and Timeline Polish Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Tighten the free tier (25 Safe photos, 3 smart albums), make visual image search a Pro capability entered from the photo viewer's top bar, add calm every-third-open Pro cards to Smart Cleanup and People, and shorten timeline month headers.

**Architecture:** Product limits stay in `FreeTier`. A new reusable `ProUpsell` card renders the in-place Pro explanation, while `ProPaywall` remains the full purchase page. Entry-point gating happens at the action (viewer top-bar menu, smart-album Create) so no free user reaches a paid flow and then gets refused. The photo viewer's top bar gains a magnifier between the capture date and the favorite heart, opening a drop menu with the two image-search scopes.

**Tech Stack:** Kotlin, AndroidX, AppCompatActivity, ViewBinding, SharedPreferences, JUnit 4 (plain JVM tests only), Gradle.

**Spec:** This document. Requirements and decisions were settled with the user on 2026-12-06; the indexing controls named in the request already exist on the Indexing page and are verified, not rebuilt.

## Global Constraints

- `versionCode` stays `8`; no Play upload is part of this work.
- Do not commit or push until the user explicitly says so. Verification stops at a clean working tree build.
- Radius system: search/chips/pills/buttons 2dp, cards 3dp, album covers 6dp. New paywall cards use 2dp.
- Text search, folder browsing and the existing Indexing page stay free and unchanged.
- Visual image search (whole image and part of image) is Pro at every entry point.
- Safe cap moves 50 â†’ 25; smart-album cap moves 5 â†’ 3.
- Pro cards appear on every 3rd open of Smart Cleanup and People; first appearance is the 3rd open. They must not re-show on resume, rotation, or returning from the Pro page.
- Add no new dependency and no Room schema migration.
- Plain JVM tests only: no `Context`, no `android.net.Uri`, no Robolectric in `app/src/test`.
- Existing test suites, `lintVitalRelease` and `assembleRelease` must stay green.

## Review Focus

- Free user opens a photo and taps the top-bar magnifier: a card appears; neither **Whole image** nor **Part of image** runs.
- Free user opens a photo from a folder branch: the same top-bar gate applies.
- Pro user taps the magnifier and gets both image scopes with no card.
- Card cadence survives leaving and returning to the screen: Smart Cleanup/People show on the 3rd, 6th, 9th opening, not on resume or rotation.
- Empty People page (no faces yet) does not advertise naming.
- Existing vaults above 25 photos stay readable; only new moves in are blocked at 25.
- The viewer top bar keeps its 44dp touch targets with the magnifier added, and the centered date does not collide with it.
- Timeline headers read `DEC 2026` / `Dec 2026` while grouping and ordering are unchanged.

---

## File Structure

| File | Responsibility |
|---|---|
| `app/src/main/java/com/devomind/gallerysearch/FreeTier.kt` | new cap values and the visual-search predicate |
| `app/src/main/java/com/devomind/gallerysearch/ProUpsell.kt` | reusable Pro card + cadence entry points (new) |
| `app/src/main/java/com/devomind/gallerysearch/ProUpsellCadence.kt` | pure every-Nth-open rule (new) |
| `app/src/main/java/com/devomind/gallerysearch/IndexPreferences.kt` | per-surface open counters |
| `app/src/main/res/layout/dialog_pro_upsell.xml` | card layout (new) |
| `app/src/main/res/drawable/pro_upsell_bg.xml` | 2dp card background (new) |
| `app/src/main/java/com/devomind/gallerysearch/MainActivity.kt` | smart-album card, viewer result gate |
| `app/src/main/res/layout/activity_viewer.xml` | magnifier in the viewer top bar |
| `app/src/main/java/com/devomind/gallerysearch/ViewerActivity.kt` | top-bar image-search menu and Pro gate |
| `app/src/main/java/com/devomind/gallerysearch/SmartCleanupActivity.kt` | every-3rd-open card |
| `app/src/main/java/com/devomind/gallerysearch/PersonAlbumsActivity.kt` | every-3rd-open naming card |
| `app/src/main/java/com/devomind/gallerysearch/PersonDetailActivity.kt` | short timeline month |
| `app/src/main/java/com/devomind/gallerysearch/ProActivity.kt` + `activity_pro.xml` | add visual search to the comparison |
| `app/src/main/res/values/strings.xml` | all card, menu and comparison copy |
| `app/src/test/java/com/devomind/gallerysearch/FreeTierTest.kt` | cap + visual-search boundary tests |
| `app/src/test/java/com/devomind/gallerysearch/ProUpsellCadenceTest.kt` | cadence tests (new) |

---

### Task 1: Free tier values and visual-search predicate

**Files:**
- Modify: `app/src/main/java/com/devomind/gallerysearch/FreeTier.kt`
- Test: `app/src/test/java/com/devomind/gallerysearch/FreeTierTest.kt`

**Interfaces:**
- Produces: `FreeTier.FreeSafePhotos: Int = 25`
- Produces: `FreeTier.FreeSmartAlbums: Int = 3`
- Produces: member `FreeTier.visualSearchLocked(unlocked: Boolean): Boolean`

- [ ] **Step 1: Write the failing tests**

Add to `FreeTierTest`:

```kotlin
@Test
fun theShippedFreeLimitsAreThreeAlbumsAndTwentyFiveSafePhotos() {
    assertEquals(3, FreeTier.FreeSmartAlbums)
    assertEquals(25, FreeTier.FreeSafePhotos)
}

@Test
fun visualSearchIsPaidAtEveryEntryPoint() {
    assertTrue(FreeTier.visualSearchLocked(unlocked = false))
    assertFalse(FreeTier.visualSearchLocked(unlocked = true))
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" testDebugUnitTest --tests "*FreeTierTest"`
Expected: FAIL â€” expected `3`/`25`, actual `5`/`50`, and `visualSearchLocked` unresolved.

- [ ] **Step 3: Change the constants and add the predicate**

In `FreeTier.kt`, set `FreeSafePhotos = 25`, `FreeSmartAlbums = 3`, and add:

```kotlin
/** Visual search â€” a selected photo or region as the query â€” is the paid capability. Text search is not. */
fun visualSearchLocked(unlocked: Boolean): Boolean = !unlocked
```

Leave `safeRoom`, `smartAlbumsBlocked`, cleanup and compression rules untouched; they read the constants.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" testDebugUnitTest --tests "*FreeTierTest"`
Expected: PASS.

- [ ] **Step 5: Stop**

Do not commit; the user has not authorized a commit.

---

### Task 2: Reusable Pro upsell card and cadence

**Files:**
- Create: `app/src/main/java/com/devomind/gallerysearch/ProUpsellCadence.kt`
- Create: `app/src/main/java/com/devomind/gallerysearch/ProUpsell.kt`
- Create: `app/src/main/res/layout/dialog_pro_upsell.xml`
- Create: `app/src/main/res/drawable/pro_upsell_bg.xml`
- Modify: `app/src/main/java/com/devomind/gallerysearch/IndexPreferences.kt`
- Modify: `app/src/main/res/values/strings.xml`
- Test: `app/src/test/java/com/devomind/gallerysearch/ProUpsellCadenceTest.kt`

**Interfaces:**
- Produces: `object ProUpsellCadence { const val EVERY_NTH_OPEN: Int = 3; fun shouldShow(openNumber: Int): Boolean }`
- Produces: `IndexPreferences.nextProUpsellOpen(context: Context, surface: String): Int`
- Produces: `IndexPreferences.proUpsellOpenCount(context: Context, surface: String): Int`
- Produces: `ProUpsell.showImageSearch(activity: Activity)`
- Produces: `ProUpsell.showSmartAlbumLimit(activity: Activity)`
- Produces: `ProUpsell.showCleanupIfDue(activity: Activity)`
- Produces: `ProUpsell.showPeopleIfDue(activity: Activity)`

- [ ] **Step 1: Write the failing cadence test**

`ProUpsellCadenceTest.kt`:

```kotlin
class ProUpsellCadenceTest {
    @Test fun theCardWaitsForTheThirdOpen() {
        assertEquals(3, ProUpsellCadence.EVERY_NTH_OPEN)
    }

    @Test fun itShowsOnEveryThirdOpenOnly() {
        val shown = (1..9).filter { ProUpsellCadence.shouldShow(it) }
        assertEquals(listOf(3, 6, 9), shown)
    }

    @Test fun itNeverShowsOnTheFirstOrSecondOpen() {
        assertFalse(ProUpsellCadence.shouldShow(0))
        assertFalse(ProUpsellCadence.shouldShow(1))
        assertFalse(ProUpsellCadence.shouldShow(2))
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" testDebugUnitTest --tests "*ProUpsellCadenceTest"`
Expected: FAIL â€” `ProUpsellCadence` unresolved.

- [ ] **Step 3: Implement the cadence rule**

`ProUpsellCadence.kt` (no Android imports):

```kotlin
package com.devomind.gallerysearch

/** Every third open is a nudge, not every open. First card is the third visit. */
object ProUpsellCadence {
    const val EVERY_NTH_OPEN = 3
    fun shouldShow(openNumber: Int): Boolean = openNumber > 0 && openNumber % EVERY_NTH_OPEN == 0
}
```

- [ ] **Step 4: Add per-surface counters**

In `IndexPreferences`, add a key prefix and two methods:

```kotlin
private const val KeyProUpsellOpenPrefix = "pro_upsell_opens_"

fun proUpsellOpenCount(context: Context, surface: String): Int =
    context.getSharedPreferences(PrefName, Context.MODE_PRIVATE)
        .getInt(KeyProUpsellOpenPrefix + surface, 0)

fun nextProUpsellOpen(context: Context, surface: String): Int {
    val prefs = context.getSharedPreferences(PrefName, Context.MODE_PRIVATE)
    val key = KeyProUpsellOpenPrefix + surface
    val next = prefs.getInt(key, 0) + 1
    prefs.edit().putInt(key, next).apply()
    return next
}
```

- [ ] **Step 5: Add the card layout and background**

`pro_upsell_bg.xml`:

```xml
<shape xmlns:android="http://schemas.android.com/apk/res/android" android:shape="rectangle">
    <solid android:color="@color/metroBgSecondary" />
    <stroke android:width="1dp" android:color="@color/metroBgSurface" />
    <corners android:radius="2dp" />
</shape>
```

`dialog_pro_upsell.xml` is a vertical `LinearLayout` with `layout_margin="16dp"`, `background="@drawable/pro_upsell_bg"`, `padding="24dp"`. Children, in order:

1. `@+id/upsellEyebrow` â€” `TextAppearance.Metro.FieldLabel`, text `@string/pro_title`.
2. `@+id/upsellTitle` â€” 24sp, Open Sans, `metroTextPrimary`, `includeFontPadding=false`, marginTop 10dp.
3. `@+id/upsellBody` â€” `TextAppearance.Metro.BodySecondary`, lineSpacingExtra 2dp, marginTop 8dp.
4. `@+id/upsellBenefits` â€” vertical `LinearLayout`, marginTop 16dp.
5. Footer `LinearLayout` horizontal, marginTop 20dp:
   - `@+id/upsellNegative` â€” weight 1, minHeight 48dp, `@drawable/metro_row_pressed`, `TextAppearance.Metro.ButtonLabel`, `metroTextSecondary`, text `@string/upsell_not_now`.
   - `@+id/upsellPositive` â€” weight 1, minHeight 48dp, marginStart 8dp, `@drawable/onboarding_button_bg`, `TextAppearance.Metro.ButtonLabel`, `metroTextPrimary`, text `@string/upsell_see_pro`.

- [ ] **Step 6: Implement `ProUpsell`**

`ProUpsell.kt` builds the card, fills the title/body, adds one benefit row per string (18dp accent check + 13sp primary text, 8dp gap), wires **Not now** to dismiss and **See Pixa Pro** to dismiss then `ProPaywall.open(activity, reason)`. It reads `Entitlements.isUnlocked` first and returns without counting for Pro users.

Public surface content:

| Entry point | Title | Body | Benefits | Reason |
|---|---|---|---|---|
| `showImageSearch` | `upsell_image_title` | `upsell_image_body` | `upsell_image_benefit_whole`, `upsell_image_benefit_part`, `upsell_image_benefit_private` | `gate_image_search` |
| `showSmartAlbumLimit` | `upsell_albums_title` | `getString(upsell_albums_body, FreeTier.FreeSmartAlbums)` | `upsell_albums_benefit_unlimited`, `upsell_albums_benefit_reuse` | `gate_smart_albums` formatted with the cap |
| `showCleanupIfDue` | `upsell_cleanup_title` | `upsell_cleanup_body` | `upsell_cleanup_benefit_bursts`, `upsell_cleanup_benefit_sensitive`, `upsell_cleanup_benefit_documents` | `gate_cleanup` with "Smart Cleanup" |
| `showPeopleIfDue` | `upsell_people_title` | `upsell_people_body` | `upsell_people_benefit_names`, `upsell_people_benefit_private`, `upsell_people_benefit_search` | `gate_people` |

Cadence surfaces are keyed `"cleanup"` and `"people"`. `show*IfDue` calls `nextProUpsellOpen` once per call and shows only when `ProUpsellCadence.shouldShow(count)`.

- [ ] **Step 7: Add all strings**

Add to `strings.xml`:

```xml
<string name="upsell_not_now">Not now</string>
<string name="upsell_see_pro">See Pixa Pro</string>
<string name="gate_image_search">Search by image is part of Pixa Pro.</string>
<string name="upsell_image_title">Search with a photo, not a word</string>
<string name="upsell_image_body">Pixa Pro finds the same scene, object or place across your library â€” from a whole photo or just part of one. Everything stays on this phone.</string>
<string name="upsell_image_benefit_whole">Search from any photo</string>
<string name="upsell_image_benefit_part">Select part of an image</string>
<string name="upsell_image_benefit_private">On-device, even offline</string>
<string name="upsell_albums_title">You\'ve used your free smart albums</string>
<string name="upsell_albums_body">The free app saves %1$d smart albums. Pixa Pro lets you create as many as you like.</string>
<string name="upsell_albums_benefit_unlimited">Unlimited smart albums</string>
<string name="upsell_albums_benefit_reuse">Refresh and rename the ones you keep</string>
<string name="upsell_cleanup_title">Find more to clean up</string>
<string name="upsell_cleanup_body">Free cleanup already finds duplicates, similar shots, screenshots and quality issues. Pixa Pro adds the reviews that need deeper analysis.</string>
<string name="upsell_cleanup_benefit_bursts">Burst and sequence review</string>
<string name="upsell_cleanup_benefit_sensitive">Sensitive photo review</string>
<string name="upsell_cleanup_benefit_documents">Documents, receipts and QR codes</string>
<string name="upsell_people_title">Put names to faces</string>
<string name="upsell_people_body">Free People groups faces together. Pixa Pro lets you name them and add relationships like Mom or Brother â€” all on this device.</string>
<string name="upsell_people_benefit_names">Name people and add relationships</string>
<string name="upsell_people_benefit_private">Names stay on this device</string>
<string name="upsell_people_benefit_search">Find photos by the people in them</string>
<string name="pro_comparison_image_search">Search by image</string>
```

- [ ] **Step 8: Run unit tests**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" testDebugUnitTest --tests "*ProUpsellCadenceTest" --tests "*FreeTierTest"`
Expected: PASS.

- [ ] **Step 9: Stop**

Do not commit.

---

### Task 3: Smart-album limit card and Pro comparison row

**Files:**
- Modify: `app/src/main/java/com/devomind/gallerysearch/MainActivity.kt:4572-4582`
- Modify: `app/src/main/java/com/devomind/gallerysearch/ProActivity.kt`
- Modify: `app/src/main/res/layout/activity_pro.xml`

**Interfaces:**
- Consumes: `ProUpsell.showSmartAlbumLimit(activity)`
- Consumes: `FreeTier.FreeSmartAlbums`

- [ ] **Step 1: Replace the full-page gate with the card**

In `showCreateSmartAlbumDialog`, when `FreeTier.smartAlbumsBlocked(...)` is true, call:

```kotlin
ProUpsell.showSmartAlbumLimit(this)
return
```

The dialog still opens normally below the cap. Do not show the card when an album can still be created.

- [ ] **Step 2: Add visual search to the Pro comparison**

In `activity_pro.xml`, add a `ProComparisonRow` after the People row:

```xml
<LinearLayout style="@style/ProComparisonRow">
    <TextView style="@style/ProComparisonLabel" android:text="@string/pro_comparison_image_search" />
    <TextView style="@style/ProComparisonFreeValue" android:text="@string/pro_comparison_dash" />
    <TextView style="@style/ProComparisonProValue" android:text="@string/pro_comparison_included" />
</LinearLayout>
```

No Kotlin change is needed; the row is static copy and the existing constants already drive the Safe and album values.

- [ ] **Step 3: Compile**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Stop**

Do not commit.

---

### Task 4: Smart Cleanup every-third-open card

**Files:**
- Modify: `app/src/main/java/com/devomind/gallerysearch/SmartCleanupActivity.kt:147-243`

**Interfaces:**
- Consumes: `ProUpsell.showCleanupIfDue(activity)`

- [ ] **Step 1: Add the one-shot cadence call**

Add `private var cleanupUpsellChecked = false` beside the other state. At the end of `onCreate`, after `updateScanControls()`:

```kotlin
if (savedInstanceState == null && !cleanupUpsellChecked) {
    cleanupUpsellChecked = true
    binding.root.postDelayed({
        if (!isFinishing && !isDestroyed) ProUpsell.showCleanupIfDue(this)
    }, UPSELL_DELAY_MS)
}
```

Add `private const val UPSELL_DELAY_MS = 450L` to the companion. The delay lets the overview paint first.

- [ ] **Step 2: Verify by inspection**

Confirm the call is outside `onResume`, so returning from the Pro page or a category detail does not count as a new opening. Confirm rotation (`savedInstanceState != null`) does not count.

- [ ] **Step 3: Compile**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Stop**

Do not commit.

---

### Task 5: People every-third-open naming card

**Files:**
- Modify: `app/src/main/java/com/devomind/gallerysearch/PersonAlbumsActivity.kt`

**Interfaces:**
- Consumes: `ProUpsell.showPeopleIfDue(activity)`

- [ ] **Step 1: Add the cadence state**

Add:

```kotlin
private var peopleUpsellChecked = false
private var peopleUpsellArmed = false
```

Set `peopleUpsellArmed = savedInstanceState == null` in `onCreate`.

- [ ] **Step 2: Call it only after faces exist**

At the end of `loadPeople()`, after the adapter has been given the people list, add:

```kotlin
if (peopleUpsellArmed && !peopleUpsellChecked && people.isNotEmpty()) {
    peopleUpsellChecked = true
    binding.root.postDelayed({
        if (!isFinishing && !isDestroyed) ProUpsell.showPeopleIfDue(this)
    }, UPSELL_DELAY_MS)
}
```

Use a local `UPSELL_DELAY_MS = 450L` in the companion or file. An empty People page must not advertise naming.

- [ ] **Step 3: Verify by inspection**

Confirm `loadPeople()` runs on resume and rotation but `peopleUpsellChecked` prevents multiple counts in one activity instance, and `peopleUpsellArmed` prevents a rotation from counting as an open.

- [ ] **Step 4: Compile**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Stop**

Do not commit.

---

### Task 6: Viewer top-bar image-search action with drop menu

**Files:**
- Modify: `app/src/main/res/layout/activity_viewer.xml`
- Modify: `app/src/main/java/com/devomind/gallerysearch/ViewerActivity.kt`

**Interfaces:**
- Consumes: `FreeTier.visualSearchLocked(unlocked)`
- Consumes: `ProUpsell.showImageSearch(activity)`
- Produces: layout id `imageSearchBtn`
- Produces: `ViewerActivity.showImageSearchMenu(anchor: View)`

- [ ] **Step 1: Add the magnifier to the top bar**

In `activity_viewer.xml`, insert this `ImageButton` immediately before `@+id/favoriteBtn` — so it sits right of the centered capture date and left of the favorite heart:

```xml
<ImageButton
    android:id="@+id/imageSearchBtn"
    android:layout_width="44dp"
    android:layout_height="44dp"
    android:background="@drawable/metro_row_pressed"
    android:contentDescription="@string/search_by_image"
    android:padding="9dp"
    android:src="@drawable/ic_fluent_search_24_regular"
    android:tint="@color/metroTextPrimary" />
```

- [ ] **Step 2: Wire the action once**

In `bindGlobalActions`, beside the favorite listener:

```kotlin
binding.imageSearchBtn.setOnClickListener { showImageSearchMenu(it) }
```

- [ ] **Step 3: Add the gated drop menu**

```kotlin
private fun showImageSearchMenu(anchor: View) {
    if (FreeTier.visualSearchLocked(Entitlements.isUnlocked(this))) {
        MetroDropdownMenu.show(
            anchor,
            listOf(MetroDropdownMenu.Item(getString(R.string.search_by_image)) {
                ProUpsell.showImageSearch(this)
            })
        )
        return
    }
    MetroDropdownMenu.show(
        anchor,
        listOf(
            MetroDropdownMenu.Item(getString(R.string.search_whole_image)) { searchWholeImage() },
            MetroDropdownMenu.Item(getString(R.string.search_part_image)) { enterCropMode() }
        )
    )
}
```

Add the two menu strings to `strings.xml`:

```xml
<string name="search_whole_image">Whole image</string>
<string name="search_part_image">Part of image</string>
```

- [ ] **Step 4: Remove the duplicate overflow entry**

Delete the `"Search image"` item from `showOverflowMenu`. The top-bar magnifier is now the single entry point for both scopes, so a free user cannot route around the gate through the overflow menu.

- [ ] **Step 5: Compile**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 6: Stop**

Do not commit.

---

### Task 7: Verify both image scopes are gated

**Files:**
- Read: `app/src/main/java/com/devomind/gallerysearch/ViewerActivity.kt`
- Read: `app/src/main/java/com/devomind/gallerysearch/MainActivity.kt`

**Interfaces:**
- No code change expected; Task 6 owns the gate.

- [ ] **Step 1: Confirm the free path**

Inspect `showImageSearchMenu`: a locked user gets one item that calls `ProUpsell.showImageSearch`; neither `searchWholeImage()` nor `enterCropMode()` is reachable. Inspect `showOverflowMenu`: no `Search image` item remains.

- [ ] **Step 2: Confirm the Pro path**

A Pro user gets **Whole image** and **Part of image**, which call the existing scope methods unchanged.

- [ ] **Step 3: Confirm the folder branch**

Photos opened from the Folders page use the same `ViewerActivity`, so the same top-bar gate covers them. `MainActivity`'s `viewerLauncher` also refuses `ExtraFindSimilarUri` when locked, as defence in depth (see Task 10).

- [ ] **Step 4: Report**

Record the inspection result in the final summary. Do not change code.

---

### Task 8: Short timeline month headers

**Files:**
- Modify: `app/src/main/java/com/devomind/gallerysearch/MainActivity.kt:304`
- Modify: `app/src/main/java/com/devomind/gallerysearch/PersonDetailActivity.kt:49`

**Interfaces:**
- No new interface.

- [ ] **Step 1: Change only the timeline month formatter**

In both files change:

```kotlin
DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())
```

to:

```kotlin
DateTimeFormatter.ofPattern("MMM yyyy", Locale.getDefault())
```

Do not change `dayFormatter`, the viewer's date formats, or the date picker's month title.

- [ ] **Step 2: Verify by inspection**

Confirm both formatters feed only timeline header subtitles (`safeFormat(monthFormatter, ...)`) and that grouping still uses `YearMonth`.

- [ ] **Step 3: Compile**

Run: `.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 4: Stop**

Do not commit.

---

### Task 9: Verify the existing indexing controls

**Files:**
- Read: `app/src/main/java/com/devomind/gallerysearch/IndexingActivity.kt`
- Read: `app/src/main/java/com/devomind/gallerysearch/IndexPreferences.kt`
- Read: `app/src/main/java/com/devomind/gallerysearch/IndexWorker.kt`
- Read: `app/src/main/java/com/devomind/gallerysearch/IndexScopeStore.kt`

**Interfaces:**
- No code change expected.

- [ ] **Step 1: Confirm charging-only is wired end to end**

Check `IndexingActivity.bindPower` persists `setChargingOnlyIndexing`, `IndexWorker` adds `setRequiresCharging(true)` when the pref is on, and `FaceIndexWorker` defers when unplugged.

- [ ] **Step 2: Confirm selected-folder indexing is wired end to end**

Check `IndexingActivity.loadFolders/saveFolderScopeNow` persist `IndexScopeStore`, and `IndexWorker`/`FaceIndexWorker` filter the scan by that scope.

- [ ] **Step 3: Report only**

Record the result in the final summary. Do not change the Indexing page; the user chose to leave these controls there.

- [ ] **Step 4: Stop**

Do not commit.

---

### Task 10: Full verification

**Files:**
- No new files.

- [ ] **Step 1: Run unit tests, lint and release build**

PowerShell:

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat --console=plain --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1024m" testDebugUnitTest lintVitalRelease assembleRelease
```

Expected: all test suites pass, `lintVitalRelease` clean, `assembleRelease` succeeds.

- [ ] **Step 2: Check the diff for forbidden changes**

Run: `git status --short` and `git diff --stat`.
Expected: only the files in this plan; `versionCode` unchanged; no new dependency; no schema migration.

- [ ] **Step 3: Stop**

Do not commit or push. Report the build result and wait for the user's authorization.

---

## Execution Notes

- This machine has limited RAM. Use `-Xmx1024m` and `--max-workers=1`; do not raise the Gradle daemon heap.
- `git push` writes to stderr and PowerShell reports exit 1 even on success; if the user later authorizes a push, verify with `git ls-remote origin refs/heads/main` matching `git rev-parse HEAD`.
- If the user authorizes commits later, commit in task-sized units with `git commit -F <tempfile>` and the repository's existing message style.
