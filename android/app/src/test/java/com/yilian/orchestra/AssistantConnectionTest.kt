package com.yilian.orchestra

import java.net.ConnectException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class AssistantConnectionTest {
    @Test fun emulatorPackageIsDetectedBeforeAPhysicalPhoneSendsARequest() {
        assertEquals(ServiceAddressProblem.EMULATOR_ADDRESS, serviceAddressProblem("http://10.0.2.2:8174", false))
        assertEquals(ServiceAddressProblem.UNCONFIGURED, serviceAddressProblem("", false))
        assertNull(serviceAddressProblem("http://10.0.2.2:8174", true))
        assertNull(serviceAddressProblem("https://orchestra.example.test/app", false))
        assertEquals(ServiceAddressProblem.EMULATOR_ADDRESS, serviceAddressProblem("http://10.0.3.2:8174/api", false))
    }

    @Test fun transportFailuresGiveAnActionWithoutPrintingPrivateSocketDetails() {
        val raw = "failed to connect to 10.0.2.2 from 10.42.96.137"
        val failure = ConnectException(raw)
        assertEquals(ServiceTransportProblem.UNREACHABLE, serviceTransportProblem(failure))
        assertEquals(ServiceTransportProblem.TIMEOUT, serviceTransportProblem(SocketTimeoutException(raw)))
        val userMessage = ServiceTransportProblem.UNREACHABLE.message
        assertFalse(userMessage.contains("10.42"))
        assertTrue(userMessage.contains("确认"))
    }

    @Test fun greetingStaysOnDeviceButMessagesWithActualRequestsAreRoutedNormally() {
        assertTrue(isAssistantGreeting(" 你好！ "))
        assertTrue(isAssistantGreeting("Hello?"))
        assertFalse(isAssistantGreeting("你好，帮我查天气"))
        assertFalse(isAssistantGreeting("安排明天看资料"))
    }
}
