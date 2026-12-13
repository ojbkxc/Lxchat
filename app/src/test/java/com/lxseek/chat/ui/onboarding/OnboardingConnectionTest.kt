package com.lxseek.chat.ui.onboarding

import com.lxseek.chat.api.ModelFetchEmptyResultException
import com.lxseek.chat.api.ModelFetchHttpException
import com.lxseek.chat.api.ModelFetchInvalidResponseException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

class OnboardingConnectionTest {
    @Test
    fun connectionFailuresUseCategoriesRatherThanProviderErrorText() {
        assertEquals(OnboardingConnectionIssue.AUTH, onboardingConnectionIssue(ModelFetchHttpException(401, "key detail")))
        assertEquals(OnboardingConnectionIssue.AUTH, onboardingConnectionIssue(ModelFetchHttpException(403, null)))
        assertEquals(OnboardingConnectionIssue.ADDRESS, onboardingConnectionIssue(ModelFetchHttpException(404, null)))
        assertEquals(OnboardingConnectionIssue.ADDRESS, onboardingConnectionIssue(UnknownHostException()))
        assertEquals(OnboardingConnectionIssue.EMPTY, onboardingConnectionIssue(ModelFetchEmptyResultException()))
        assertEquals(OnboardingConnectionIssue.RESPONSE, onboardingConnectionIssue(ModelFetchInvalidResponseException(IOException())))
        assertEquals(OnboardingConnectionIssue.FAILED, onboardingConnectionIssue(ModelFetchHttpException(503, null)))
    }

    @Test
    fun addressesAllowLocalAndHostedHttpButRejectCredentialAndQueryFields() {
        assertTrue(isOnboardingAddressValid("http://192.168.1.100:11434"))
        assertTrue(isOnboardingAddressValid(" https://gateway.example/v1 "))
        assertTrue(isOnboardingAddressValid("http://[::1]:11434"))
        assertFalse(isOnboardingAddressValid("https://user:secret@gateway.example"))
        assertFalse(isOnboardingAddressValid("https://gateway.example?key=secret"))
        assertFalse(isOnboardingAddressValid("https://gateway.example/#fragment"))
        assertFalse(isOnboardingAddressValid("https://gateway.example:65536"))
        assertFalse(isOnboardingAddressValid("file:///tmp/model"))
        assertFalse(isOnboardingAddressValid("https://"))
    }
}
