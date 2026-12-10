package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import java.nio.charset.StandardCharsets

class FailureLogText {
  private static final int MAX_LINE_BYTES = 2048

  @NonCPS
  static Map lines(String text, boolean partialStart) {
    def values = text.replace('\r\n', '\n').replace('\r', ' ').split('\n', -1).toList()
    if (partialStart) {
      values.remove(0)
    }
    // A closing marker without an opening marker means the window starts inside a key.
    if (partialStart) {
      int begin = values.findIndexOf { it.contains('-----BEGIN ') && it.contains('PRIVATE KEY-----') }
      int end = values.findIndexOf { it.contains('-----END ') && it.contains('PRIVATE KEY-----') }
      if (end >= 0 && (begin < 0 || end < begin)) {
        values = values.drop(end + 1)
      }
    }
    List<String> safe = []
    boolean truncated = false
    boolean privateKey = false
    boolean nextSecret = false
    for (String value : values) {
      value = stripAnsi(value)
      if (nextSecret) {
        safe << '[REDACTED]'
        nextSecret = false
        continue
      }
      if (value ==~ /(?i)\s*["']?(?:proxy[-_]?authorization|authorization|(?:[a-z0-9]+[_-])*(?:password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key|credential))["']?\s*[:=]\s*/) {
        nextSecret = true
      }
      if (value.contains('-----BEGIN ') && value.contains('PRIVATE KEY-----')) {
        privateKey = true
        safe << '[REDACTED]'
      }
      if (privateKey) {
        if (value.contains('-----END ') && value.contains('PRIVATE KEY-----')) {
          privateKey = false
        }
        continue
      }
      if (!value.trim() || value.startsWith('[Pipeline]')) {
        continue
      }
      String masked = redact(value)
      if (masked.getBytes(StandardCharsets.UTF_8).length > MAX_LINE_BYTES) {
        masked = fit(masked)
        truncated = true
      }
      safe << masked
    }
    return [lines: safe, truncated: truncated]
  }

  @NonCPS
  static String label(String value) {
    return fit(redact(stripAnsi(value.replaceAll(/[\r\n]/, ' ')))) ?: 'Stage'
  }

  @NonCPS
  private static String stripAnsi(String value) {
    return value.replaceAll(/\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)/, '')
      .replaceAll(/\u001B\[[0-?]*[ -\/]*[@-~]/, '')
  }

  @NonCPS
  private static String redact(String value) {
    if (value.find(/[\p{Cc}\uFFFD]/) || value.trim() ==~ /[A-Za-z0-9+\/=_-]{40,}/) {
      return '[REDACTED]'
    }
    return value.replaceAll(/(?i)\b([a-z][a-z0-9+.-]{0,20}:\/\/)[^\/\s@]+@/, '$1[REDACTED]@')
      .replaceAll(/(?i)(\b(?:proxy[-_]?authorization|authorization|(?:[a-z0-9]{1,40}[_-]){0,8}(?:password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key(?:[_-]?id)?|signature|sig|credential))["']?\s*[:=]\s*).*/, '$1[REDACTED]')
      .replaceAll(/(?i)\b(?:Bearer|Basic)\s+\S+/, '[REDACTED]')
      .replaceAll(/\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b/, '[REDACTED]')
      .replaceAll(/\b(?:AKIA|ASIA)[A-Z0-9]{16}\b/, '[REDACTED]')
  }

  @NonCPS
  private static String fit(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8)
    if (bytes.length <= MAX_LINE_BYTES) {
      return value
    }
    int end = MAX_LINE_BYTES - 3
    while ((bytes[end] & 0xc0) == 0x80) {
      end--
    }
    return new String(bytes, 0, end, StandardCharsets.UTF_8) + '…'
  }
}
