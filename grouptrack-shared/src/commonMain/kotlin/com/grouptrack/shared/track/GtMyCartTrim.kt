package com.grouptrack.shared.track

/**
 * MYCARTREC2B-2026-12-05 (Fred 12-05 17:40-17:43): MY CART REMOVES THE LEAD CART'S TRAIL AS IT OVERTAKES IT -- my cart's calculation, on
 * my tablet: how far along the lead's path MY CART has driven (the lead drove it minutes or miles ago; it takes no part). MOVED AS IS from
 * LeadCartProcess.trimTo (TRIM-2026-10-20, Fred 10-20 14:49-14:56); fed by my RECORDED points (GtRide, GtTrackEntry.Mine).
 *
 * TRIM-2026-10-20: one MY-CART position. Searching FORWARD ONLY from the last cut, in the lead's time order: the first lead-track SEGMENT
 * within 50 m of my cart (segments, not points -- the lead's fixes are ~160 m apart at speed, so my cart can sit ON his line yet
 * > 50 m from both ends; the desk test then jumped 10 km to the return leg of an out-and-back), then on while the next segments are
 * still within 50 m AND my cart is level with the joint (within 50 m of it -- at a twist the next segment can pass near me while its
 * start is 350-500 m on; the desk test cut that far ahead). The display is cut at that segment's START, BY TIME.
 * DRIVING ORDER: the cut moves ahead along the lead's line no further than MY CART HAS DRIVEN since the last cut (+150 m) -- a
 * parked cart cannot pass a loop that came back to it (desk test: lead parked at home, 10 km loop, home again while I was still
 * parked -> the cut jumped to his return). My movement counts in steps of 5 m or more (GPS jitter is not driving).
 * No segment within reach (my cart off the lead's path) = nothing trimmed. Only the DISPLAY is trimmed: the written lead track stays
 * whole (fills, polyline pins and other carts' off-track still use all of it). All times UTC epoch ms -- never local time.
 */
class GtMyCartTrim {
    companion object { const val TRIM_M = 50.0; const val TRIM_SLACK_M = 150.0 }   // TRIM-2026-10-20: level = within 50 m; the cut runs at most 150 m past what I drove
    private var myLast: TrackPoint? = null   // TRIM-2026-10-20. CODE RULE 1: null = no my-cart position yet (nothing driven to count)
    private var myTravelM = 0.0              // TRIM-2026-10-20: metres my cart has driven since the last cut (steps >= 5 m)
    fun reset() { myLast = null; myTravelM = 0.0 }
    /** One my-cart position against the lead's shown line [l] and its current cut [trimMs] (0 = nothing trimmed).
     *  Returns the NEW cut (UTC ms) when the shown track changes. CODE RULE 1 (return): null = no change. */
    fun trimTo(my: TrackPoint, l: List<WPoint>, trimMs: Long): Long? {
        val ml = myLast
        if (ml == null) myLast = my else { val d = TrackGeo.metres(ml, my); if (d >= 5.0) { myTravelM += d; myLast = my } }
        if (l.size < 2) return null
        val j = l.indexOfFirst { it.tMs >= trimMs }
        if (j < 0) return null
        fun pt(k: Int) = TrackPoint(l[k].lat, l[k].lon)
        fun near(k: Int) = TrackGeo.metresToSegment(my, pt(k - 1), pt(k)) <= TRIM_M
        var i = maxOf(1, j + 1)   // segment i = l[i-1] -> l[i], starting at or after the last cut
        var along = 0.0           // the lead's line skipped so far (metres)
        while (i < l.size && !near(i)) {
            if (trimMs > 0L && along > myTravelM + TRIM_SLACK_M) return null   // further than I have driven: not reached yet
            along += TrackGeo.metres(pt(i - 1), pt(i)); i++
        }
        if (i >= l.size) return null
        if (trimMs > 0L && along > myTravelM + TRIM_SLACK_M) return null
        while (i + 1 < l.size && near(i + 1) && TrackGeo.metres(my, pt(i)) <= TRIM_M) i++   // on only when level with the JOINT (twists)
        if (l[i - 1].tMs <= trimMs) return null
        myTravelM = 0.0
        return l[i - 1].tMs
    }
}
