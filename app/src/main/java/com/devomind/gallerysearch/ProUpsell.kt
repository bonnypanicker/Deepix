package com.devomind.gallerysearch

import android.app.Activity
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.devomind.gallerysearch.databinding.DialogProUpsellBinding

/**
 * The in-place Pro explanation that sits between a free user's action and the full paywall.
 *
 * [ProPaywall] is a page: it is the right place to compare and buy, and the wrong thing to throw at
 * someone who just tapped a tile. This card names the feature they reached for, lists what Pro adds,
 * and leaves a plain "Not now". The paid page remains one tap away for anyone who wants it.
 *
 * Smart Cleanup and People open for reasons of their own, so their cards are rationed by
 * [ProUpsellCadence]. Image search, the smart-album cap and the count after each smart album is
 * saved are direct answers to something the user just did, and appear when that happens.
 */
object ProUpsell {

    private const val SurfaceCleanup = "cleanup"
    private const val SurfacePeople = "people"

    fun showImageSearch(activity: Activity) = show(
        activity = activity,
        title = activity.getString(R.string.upsell_image_title),
        body = activity.getString(R.string.upsell_image_body),
        benefits = listOf(
            R.string.upsell_image_benefit_whole,
            R.string.upsell_image_benefit_part,
            R.string.upsell_image_benefit_private
        ),
        reason = activity.getString(R.string.gate_image_search)
    )

    fun showSmartAlbumLimit(activity: Activity) = show(
        activity = activity,
        title = activity.getString(R.string.upsell_albums_title),
        body = activity.getString(R.string.upsell_albums_body, FreeTier.FreeSmartAlbums),
        benefits = listOf(
            R.string.upsell_albums_benefit_unlimited,
            R.string.upsell_albums_benefit_reuse
        ),
        reason = activity.getString(R.string.gate_smart_albums, FreeTier.FreeSmartAlbums)
    )

    /**
     * The notice after each smart album is saved. It answers "where am I, and what happens at 4"
     * while the album is still on screen, so the cap is never a surprise later.
     */
    fun showSmartAlbumProgress(activity: Activity, used: Int) = show(
        activity = activity,
        title = activity.getString(
            R.string.upsell_albums_progress_title, used, FreeTier.FreeSmartAlbums
        ),
        body = activity.getString(R.string.upsell_albums_body, FreeTier.FreeSmartAlbums),
        benefits = listOf(
            R.string.upsell_albums_benefit_unlimited,
            R.string.upsell_albums_benefit_reuse
        ),
        reason = activity.getString(R.string.gate_smart_albums, FreeTier.FreeSmartAlbums),
        positiveLabel = activity.getString(R.string.upsell_get_pro)
    )

    /** A free tap on "index only while charging": the switch stays off until Pro. */
    fun showChargingOnly(activity: Activity) = show(
        activity = activity,
        title = activity.getString(R.string.upsell_charging_title),
        body = activity.getString(R.string.upsell_charging_body),
        benefits = listOf(
            R.string.upsell_charging_benefit_wall,
            R.string.upsell_charging_benefit_night
        ),
        reason = activity.getString(R.string.gate_charging_only),
        positiveLabel = activity.getString(R.string.upsell_get_pro)
    )

    /** A free tap on the folder picker on the Indexing page. */
    fun showCustomFolders(activity: Activity) = show(
        activity = activity,
        title = activity.getString(R.string.upsell_folders_title),
        body = activity.getString(R.string.upsell_folders_body),
        benefits = listOf(
            R.string.upsell_folders_benefit_choose,
            R.string.upsell_folders_benefit_quiet
        ),
        reason = activity.getString(R.string.gate_custom_folders),
        positiveLabel = activity.getString(R.string.upsell_get_pro)
    )

    /** The third opening of Smart Cleanup, never the first or a return from a detail page. */
    fun showCleanupIfDue(activity: Activity) {
        if (Entitlements.isUnlocked(activity)) return
        val openNumber = IndexPreferences.nextProUpsellOpen(activity, SurfaceCleanup)
        if (!ProUpsellCadence.shouldShow(openNumber)) return
        show(
            activity = activity,
            title = activity.getString(R.string.upsell_cleanup_title),
            body = activity.getString(R.string.upsell_cleanup_body),
            benefits = listOf(
                R.string.upsell_cleanup_benefit_bursts,
                R.string.upsell_cleanup_benefit_sensitive,
                R.string.upsell_cleanup_benefit_documents
            ),
            reason = activity.getString(R.string.gate_cleanup, activity.getString(R.string.smart_cleanup_title))
        )
    }

    /** The third opening of People, and only once there is a face worth naming. */
    fun showPeopleIfDue(activity: Activity) {
        if (Entitlements.isUnlocked(activity)) return
        val openNumber = IndexPreferences.nextProUpsellOpen(activity, SurfacePeople)
        if (!ProUpsellCadence.shouldShow(openNumber)) return
        show(
            activity = activity,
            title = activity.getString(R.string.upsell_people_title),
            body = activity.getString(R.string.upsell_people_body),
            benefits = listOf(
                R.string.upsell_people_benefit_names,
                R.string.upsell_people_benefit_private,
                R.string.upsell_people_benefit_search
            ),
            reason = activity.getString(R.string.gate_people)
        )
    }

    private fun show(
        activity: Activity,
        title: String,
        body: String,
        benefits: List<Int>,
        reason: String,
        positiveLabel: String? = null
    ) {
        if (Entitlements.isUnlocked(activity)) return
        val binding = DialogProUpsellBinding.inflate(activity.layoutInflater)
        binding.upsellTitle.text = title
        binding.upsellBody.text = body
        if (positiveLabel != null) binding.upsellPositive.text = positiveLabel
        benefits.forEach { binding.upsellBenefits.addView(benefitRow(activity, it)) }

        val dialog = AlertDialog.Builder(activity, R.style.Theme_GallerySearch_Dialog)
            .setView(binding.root)
            .create()
        binding.upsellNegative.setOnClickListener { dialog.dismiss() }
        binding.upsellPositive.setOnClickListener {
            dialog.dismiss()
            ProPaywall.open(activity, reason)
        }
        // The footer must stay reachable at a large font scale or on a short window: if the card
        // wants more than four fifths of the screen, keep the footer fixed and let the top scroll.
        dialog.setOnShowListener {
            val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.8f).toInt()
            binding.root.post {
                if (binding.root.height <= maxHeight) return@post
                binding.root.layoutParams?.let { it.height = maxHeight }
                binding.upsellScroll.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
                binding.root.requestLayout()
            }
        }
        dialog.show()
    }

    private fun benefitRow(activity: Activity, textRes: Int): View {
        val text = TextView(activity).apply {
            setText(textRes)
            setTextColor(ContextCompat.getColor(activity, R.color.metroTextPrimary))
            textSize = 13f
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(activity, 10) }
        }
        val check = ImageView(activity).apply {
            setImageResource(R.drawable.ic_fluent_checkmark_24_regular)
            imageTintList = ColorStateList.valueOf(DesignTokens.accent(activity))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18))
        }
        return LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 5), 0, dp(activity, 5))
            addView(check)
            addView(text)
        }
    }

    private fun dp(activity: Activity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()
}
