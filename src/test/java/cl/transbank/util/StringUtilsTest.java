package cl.transbank.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StringUtilsTest {

  @Test
  void emptyFollowsIsBlank() {
    assertTrue(StringUtils.isEmpty(null));
    assertTrue(StringUtils.isEmpty(" \t\n"));
    assertTrue(StringUtils.isEmpty("\u3000"));
    assertFalse(StringUtils.isEmpty("\u0000"));
    assertFalse(StringUtils.isEmpty("\u00A0"));
    assertFalse(StringUtils.isEmpty("abc"));
  }
}
