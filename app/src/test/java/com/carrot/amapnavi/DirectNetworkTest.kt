package com.carrot.amapnavi

import org.junit.Test
import org.junit.Assert.assertEquals
import java.net.Proxy
import java.net.URI

class DirectNetworkTest {
    @Test fun appNetworkAlwaysChoosesDirect() {
        for (url in listOf("https://api.tenclass.net/xiaozhi/ota/", "wss://api.xiaozhi.me/", "https://restapi.amap.com/", "ws://192.168.0.2/")) {
            assertEquals(listOf(Proxy.NO_PROXY),DirectSelector.select(URI(url)))
        }
    }
}
