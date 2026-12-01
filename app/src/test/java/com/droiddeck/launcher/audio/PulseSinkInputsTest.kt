package com.droiddeck.launcher.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class PulseSinkInputsTest {
    @Test fun readsTheFirstColumnOfEachStream() {
        val out = "12\t0\t34\tprotocol-native.c\tfloat32le 2ch 48000Hz\n15\t0\t35\tprotocol-native.c\ts16le 2ch 44100Hz\n"
        assertEquals(listOf("12", "15"), PulseAudioComponent.sinkInputIds(out))
    }

    @Test fun nothingPlayingOrNoAnswerGivesNoIds() {
        assertEquals(emptyList<String>(), PulseAudioComponent.sinkInputIds(""))
        assertEquals(emptyList<String>(), PulseAudioComponent.sinkInputIds(null))
    }

    @Test fun ignoresLinesThatAreNotStreams() {
        assertEquals(listOf("3"), PulseAudioComponent.sinkInputIds("Warning: something\n3\t1\t2\tx\n\n"))
    }
}
