package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.tr

/**
 * How a device keeps up, in words, for the Listen together page (phone and Windows). [here]: this device itself, as against
 * someone else's in the list.
 */
fun partyWords(step: PartyStep, note: PartyNote, here: Boolean, hostName: String): String = when (note) {
    PartyNote.AWAY -> if (here) tr(R.string.you_paused_or_played_something_else, hostName) else tr(R.string.party_own_way)
    PartyNote.ADDING -> tr(R.string.party_adding)
    PartyNote.WONT_PLAY -> if (here) tr(R.string.party_wont_play) else tr(R.string.party_wont_play_there)
    PartyNote.LOOKING -> tr(R.string.party_looking, hostName)
    PartyNote.HOST_LOADING -> tr(R.string.party_host_loading, hostName)
    PartyNote.ROUGH -> tr(R.string.party_roughly)
    PartyNote.LOSSLESS -> if (step == PartyStep.IN_STEP) tr(R.string.party_in_step) else tr(R.string.party_lossless)
    PartyNote.LOADING, PartyNote.NONE -> when (step) {
        PartyStep.IN_STEP -> tr(R.string.party_in_step)
        PartyStep.CATCHING_UP -> if (note == PartyNote.LOADING) tr(R.string.party_loading) else tr(R.string.party_catching_up)
        PartyStep.OUT_OF_STEP -> tr(R.string.out_of_step)
    }
}

/** [p] as the list says it, from the device that is person [you]. */
fun partyWords(p: Msg.Person, you: Int, hostName: String): String =
    partyWords(PartyStep.of(p.step) ?: PartyStep.CATCHING_UP, PartyNote.of(p.note), here = p.id == you, hostName = hostName)

/** [p]'s name in the list, with who it is when that's the host or this device. */
fun partyName(p: Msg.Person, you: Int): String =
    listOfNotNull(p.name, if (p.id == 0) tr(R.string.party_host) else null, if (p.id == you) tr(R.string.party_you) else null).joinToString(" · ")

/** The "Bluetooth delay" [ms] in words. */
fun partyDelayWords(ms: Int): String = when {
    ms > 0 -> tr(R.string.party_delay_late, ms)
    ms < 0 -> tr(R.string.party_delay_early, -ms)
    else -> tr(R.string.none)
}
