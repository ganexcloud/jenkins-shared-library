package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Cleans console output before it is sent to Teams.
 *
 * Masking is best-effort: it covers common credential formats, not every secret
 * that a command can print.
 */
class FailureLogText {
  static final int MAX_LINE_CHARS = 1000
  static final String MASK = '****'
  // Masking reads at most this many characters of a line, so its cost stays bounded.
  private static final int MASK_WINDOW = 4 * MAX_LINE_CHARS

  // Name of a value that holds a credential, as in name=value or "name": "value".
  // Quantifiers are bounded to keep the matching cost linear on long lines.
  private static final String SECRET_NAME =
    '(?:[a-z0-9_.-]{0,64}(?:password|passwd|passphrase|pwd|secret|token|api[_-]?key|access[_-]?key|' +
    'private[_-]?key|account[_-]?key|key[_-]?data|credentials?)[a-z0-9_.-]{0,64}|' +
    '(?:[a-z0-9]{1,32}[_.-]){0,4}(?:pass|pw))'
  // Quoted strings with escapes, written without recursion: a long value must not overflow the stack.
  private static final String DOUBLE_QUOTED = '"[^"\\\\]*+(?:\\\\.[^"\\\\]*+)*+"'
  private static final String SINGLE_QUOTED = '\'[^\'\\\\]*+(?:\\\\.[^\'\\\\]*+)*+\''
  private static final String QUOTED_VALUE = '(?:' + DOUBLE_QUOTED + '|' + SINGLE_QUOTED + ')'

  // A secret name on one line and its value on the next, as in Kubernetes env lists.
  private static final Pattern NAME_LINE = Pattern.compile(
    '(?i)^\\s*-?\\s*["\']?name["\']?\\s*[:=]\\s*["\']?' + SECRET_NAME + '["\']?\\s*,?\\s*$')
  private static final Pattern VALUE_LINE = Pattern.compile('(?i)^(\\s*-?\\s*["\']?value["\']?\\s*[:=]\\s*)\\S.*$')

  private static final Pattern ANSI = Pattern.compile(
    '\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)|\\u001B\\[[0-?]*[ -/]*[@-~]')
  private static final Pattern PEM_BEGIN = Pattern.compile('-----BEGIN [A-Z0-9 ]*PRIVATE KEY[A-Z ]*-----')
  private static final Pattern PEM_END = Pattern.compile('-----END [A-Z0-9 ]*PRIVATE KEY[A-Z ]*-----')

  private static final List<List> RULES = [
    // scheme://user:password@host and scheme://token@host
    [Pattern.compile('(?i)\\b([a-z][a-z0-9+.-]{1,20}://)[^/\\s@]{1,512}@'), '$1' + MASK + '@'],
    // Authorization and Proxy-Authorization headers, quoted or not
    [Pattern.compile('(?i)\\b((?:proxy-)?authorization["\']?\\s*[:=]\\s*)(["\']?)[^"\'\\r\\n]*'), '$1$2' + MASK],
    [Pattern.compile('(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{16,}'), '$1 ' + MASK],
    // "name": "value" and name='value'; the value may contain the other quote character
    [Pattern.compile('(?i)(["\']?)\\b(' + SECRET_NAME + ')\\1(\\s*[:=]\\s*)' + DOUBLE_QUOTED),
     '$1$2$1$3"' + MASK + '"'],
    [Pattern.compile('(?i)(["\']?)\\b(' + SECRET_NAME + ')\\1(\\s*[:=]\\s*)' + SINGLE_QUOTED),
     '$1$2$1$3\'' + MASK + '\''],
    // {"name": "DB_PASSWORD", "value": "..."} and Name=DB_PASSWORD,Value=...
    [Pattern.compile('(?i)(["\']?name["\']?\\s*[:=]\\s*["\']?' + SECRET_NAME +
                     '["\']?\\s*,\\s*["\']?value["\']?\\s*[:=]\\s*)(?:' + QUOTED_VALUE + '|[^\\s,}\\]]+)'),
     '$1' + MASK],
    // aws configure set aws_secret_access_key value
    [Pattern.compile('(?i)(\\bconfigure\\s+set\\s+' + SECRET_NAME + '\\s+)\\S+'), '$1' + MASK],
    // name=value and name: value, up to the next whitespace
    [Pattern.compile('(?i)\\b(' + SECRET_NAME + ')(\\s*[:=]\\s*)(?!["\'\\s])\\S+'), '$1$2' + MASK],
    // --password value, -u user:password, login ... -p value, mysql -pvalue, sshpass -p value
    [Pattern.compile('(?i)(--?(?:password|passwd|token|secret|api-key)\\s+)(?!-)\\S+'), '$1' + MASK],
    [Pattern.compile('((?:^|\\s)(?:-u|--user)(?:\\s+|=))([^\\s:]{1,256}):\\S+'), '$1$2:' + MASK],
    [Pattern.compile('(\\b(?i:login)\\b[^\\r\\n]{0,256}?\\s-p(?:\\s+|=))\\S+'), '$1' + MASK],
    [Pattern.compile('(\\b(?i:mysql|mysqldump|mysqladmin|mariadb|mariadb-dump)\\b[^\\r\\n]{0,256}?\\s-p)\\S+'),
     '$1' + MASK],
    [Pattern.compile('(\\b(?i:sshpass)\\s+-p\\s*)\\S+'), '$1' + MASK],
    // keytool -storepass value, openssl -pass value, redis-cli -a value
    [Pattern.compile('(\\s-(?:store|key|src|dest|new|srcstore|deststore|srckey|destkey)?pass(?:word)?\\s+)\\S+'),
     '$1' + MASK],
    [Pattern.compile('(\\b(?i:redis-cli)\\b[^\\r\\n]{0,256}?\\s-a\\s+)\\S+'), '$1' + MASK],
    // Environment style names such as SERVICE_ROLE_KEY=value
    [Pattern.compile('\\b([A-Z][A-Z0-9_]{0,64}_(?:KEY|KEY_ID|AUTH))(=|:\\s*)(?:' + QUOTED_VALUE + '|\\S+)'),
     '$1$2' + MASK],
    // JSON Web Tokens
    [Pattern.compile('\\beyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*'), MASK],
    // AWS access key IDs
    [Pattern.compile('\\b(?:AKIA|ASIA)[A-Z0-9]{16}\\b'), MASK],
    // GitHub, GitLab, Slack, Google, Stripe and Supabase tokens
    [Pattern.compile('\\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,}|glpat-[A-Za-z0-9_-]{20,}|' +
                     'xox[abposr]-[A-Za-z0-9-]{10,}|AIza[0-9A-Za-z_-]{35}|[rs]k_(?:live|test)_[A-Za-z0-9]{16,}|' +
                     'sbp_[a-f0-9]{40}|sb_secret_[A-Za-z0-9_-]{16,}|dckr_pat_[A-Za-z0-9_-]{20,}|' +
                     'sk-(?:proj-)?[A-Za-z0-9_-]{20,}|SG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,})'), MASK]
  ]

  // Base64 values of 32 or more characters that mix upper case, lower case and digits.
  // Hex digests and commit SHAs do not mix cases, so they remain visible. A slash ends the
  // value, so file paths stay readable; a base64 value with slashes is masked piece by piece
  // only where a piece is 32 characters or longer.
  private static final Pattern OPAQUE = Pattern.compile('(?<![A-Za-z0-9+=])[A-Za-z0-9+]{32,}={0,2}(?![A-Za-z0-9+=])')

  /**
   * Splits a log chunk into cleaned and masked lines.
   *
   * @param partialStart true when the chunk starts in the middle of the step log;
   *        its first line is then incomplete and is dropped.
   * @return [lines: List<String>, truncated: boolean]; truncated is true when a line was shortened.
   */
  @NonCPS
  static Map lines(String text, boolean partialStart) {
    List<String> raw = new ArrayList<String>(Arrays.asList(text.split('\n', -1)))
    if (partialStart && raw) {
      raw.remove(0)
      // A closing marker before any opening marker means the chunk starts inside a private key.
      int begin = raw.findIndexOf { PEM_BEGIN.matcher(it).find() }
      int end = raw.findIndexOf { PEM_END.matcher(it).find() }
      if (end >= 0 && (begin < 0 || end < begin)) {
        raw = raw.subList(end + 1, raw.size())
      }
    }

    List<String> result = []
    boolean shortened = false
    boolean insideKey = false
    boolean secretValueNext = false
    for (String value : raw) {
      String line = visibleSegment(ANSI.matcher(value).replaceAll(''))
      if (insideKey) {
        insideKey = !PEM_END.matcher(line).find()
        continue
      }
      if (PEM_BEGIN.matcher(line).find()) {
        result << MASK
        insideKey = !PEM_END.matcher(line).find()
        continue
      }
      if (!line.trim() || line.startsWith('[Pipeline]')) {
        continue
      }
      if (line.length() > MASK_WINDOW) {
        line = cut(line, MASK_WINDOW)
        shortened = true
      }
      boolean secretValue = secretValueNext
      secretValueNext = NAME_LINE.matcher(line).find()
      if (secretValue) {
        Matcher valueLine = VALUE_LINE.matcher(line)
        if (valueLine.find()) {
          line = valueLine.group(1) + MASK
        }
      }
      try {
        line = mask(line)
      } catch (StackOverflowError ignored) {
        // A line the masking rules cannot process is not sent at all.
        line = MASK
      }
      if (line.length() > MAX_LINE_CHARS) {
        line = cut(line, MAX_LINE_CHARS - 1) + '\u2026'
        shortened = true
      }
      result << line
    }
    return [lines: result, truncated: shortened]
  }

  @NonCPS
  static String mask(String line) {
    String masked = line
    for (List rule : RULES) {
      masked = ((Pattern) rule[0]).matcher(masked).replaceAll((String) rule[1])
    }
    Matcher matcher = OPAQUE.matcher(masked)
    StringBuffer buffer = new StringBuffer()
    while (matcher.find()) {
      String token = matcher.group()
      boolean mixed = token.find(/[A-Z]/) && token.find(/[a-z]/) && token.find(/[0-9]/)
      matcher.appendReplacement(buffer, Matcher.quoteReplacement(mixed ? MASK : token))
    }
    matcher.appendTail(buffer)
    return buffer.toString()
  }

  // Progress output rewrites the line with carriage returns; keep what a terminal would show.
  @NonCPS
  private static String visibleSegment(String line) {
    String[] segments = line.split('\r')
    for (int i = segments.length - 1; i >= 0; i--) {
      if (segments[i].trim()) {
        return segments[i]
      }
    }
    return ''
  }

  // Keeps the first characters of a line without splitting a surrogate pair.
  @NonCPS
  private static String cut(String line, int length) {
    int end = length
    if (Character.isHighSurrogate(line.charAt(end - 1))) {
      end--
    }
    return line.substring(0, end)
  }
}
