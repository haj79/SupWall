package org.supla.android.features.supwall

import org.junit.Assert.*
import org.junit.Test

class SupLanAccountTargetTest {
  private fun target(id: Long, email: String, server: String) =
    requireNotNull(SupLanAccountTarget.parse(id, true, email, server))

  @Test fun sameAccountAfterProfileRecreationKeepsIdentityButRequiresCurrentProfile() {
    val first = target(1, "Alice@example.invalid", "SVR.example.invalid")
    val recreated = target(7, "alice@example.invalid", "svr.example.invalid:2016")
    assertEquals(first.accountKey, recreated.accountKey)
    assertFalse(first.matchesActive(recreated))
    assertTrue(recreated.matchesActive(recreated))
  }

  @Test fun differentAccountOrServerDoesNotReuseIdentity() {
    val main = target(1, "alice@example.invalid", "main.example.invalid")
    val beta = target(2, "alice@example.invalid", "beta.example.invalid")
    val other = target(3, "bob@example.invalid", "main.example.invalid")
    assertNotEquals(main.accountKey, beta.accountKey)
    assertNotEquals(main.accountKey, other.accountKey)
    assertNotEquals(main.accountKey, target(1, "alice@example.invalid", "main.example.invalid:2017").accountKey)
    assertFalse(main.matchesActive(beta))
    assertFalse(main.matchesActive(null))
  }

  @Test fun refusesAccessIdAndInvalidEndpoints() {
    assertNull(SupLanAccountTarget.parse(1, false, "alice@example.invalid", "server.example.invalid"))
    for (host in listOf("", "server.example.invalid/path", "user@server.example.invalid", "server.example.invalid:99999")) {
      assertNull(SupLanAccountTarget.parse(1, true, "alice@example.invalid", host))
    }
    assertNull(SupLanAccountTarget.parse(1, true, "", "server.example.invalid"))
  }
}
