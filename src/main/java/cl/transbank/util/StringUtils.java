package cl.transbank.util;

/**
 * This class provides utility methods for string operations.
 */
public class StringUtils {

  /**
   * Checks if a string is null, empty or contains only white space, as defined by {@link String#isBlank()}.
   * @param str The string to check.
   * @return True if the string is null or blank, false otherwise.
   */
  public static boolean isEmpty(String str) {
    return str == null || str.isBlank();
  }
}
