package com.alnajma.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateUpdateClientTest {
    @Test fun configuredClientRequiresHttpsProjectUrlAndAnonKey() {
        assertTrue(PrivateUpdateClient("https://project.supabase.co", "public-anon-key").configured)
        assertFalse(PrivateUpdateClient("http://project.supabase.co", "public-anon-key").configured)
        assertFalse(PrivateUpdateClient("https://project.supabase.co", "").configured)
        assertFalse(PrivateUpdateClient("", "public-anon-key").configured)
    }
}
