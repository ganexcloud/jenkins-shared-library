package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import groovy.json.JsonOutput
import groovy.transform.Field
import java.nio.charset.StandardCharsets

@Field static final int MAX_FAILURE_CARD_BYTES = 24 * 1024

String formatMessageSimple(String title = '') {
  return formatCard(title, 'default', [])
}

String formatMessage(String title = '', String message = '', String testSummary = '') {
  def resultItems = []
  if (message?.trim()) {
    resultItems << [type: 'TextBlock', text: message.trim(), wrap: true]
  }

  if (testSummary?.trim()) {
    resultItems << [type: 'TextBlock', text: testSummary.trim(), wrap: true]
  }

  return formatCard(title, new JenkinsStatus().getStatusColor(), resultItems)
}

String formatMessage(String title, List<Map> resultItems, String testSummary = '') {
  def items = new ArrayList<>(resultItems ?: [])

  if (testSummary?.trim()) {
    items << [type: 'TextBlock', text: testSummary.trim(), wrap: true]
  }

  return formatCard(title, new JenkinsStatus().getStatusColor(), items)
}

/**
 * Adds the failed stage logs to the result card without exceeding MAX_FAILURE_CARD_BYTES.
 * If not even a note fits, the card without logs is returned.
 *
 * @param logs [sections: List<Map>, omitted: int, note: String or null], as built by StageFailureLogs
 */
String formatFailureLogs(String title, List<Map> resultItems, String testSummary, Map logs) {
  String base = formatMessage(title, resultItems, testSummary)
  List<Map> items = failureLogItems(logs, MAX_FAILURE_CARD_BYTES - utf8Length(base))
  if (!items) {
    return base
  }
  String payload = formatMessage(title, (resultItems ?: []) + items, testSummary)
  return utf8Length(payload) <= MAX_FAILURE_CARD_BYTES ? payload : base
}

// Shares the free space between the sections and keeps each section's newest lines.
@NonCPS
private static List<Map> failureLogItems(Map logs, int budget) {
  List<Map> items = []
  int remaining = budget
  if (logs?.note) {
    Map note = textBlock(logs.note)
    if (itemBytes(note) > remaining) {
      return []
    }
    items << note
    remaining -= itemBytes(note)
  }

  List<Map> sections = logs?.sections ?: []
  int omitted = (logs?.omitted ?: 0) as int
  remaining -= itemBytes(textBlock('Failed stages omitted: 999.'))
  int shown = 0
  for (int i = 0; i < sections.size(); i++) {
    Map section = sections[i]
    List<String> lines = section.lines ?: []
    Map heading = [type: 'TextBlock', text: escapeMarkdown(section.path), weight: 'Bolder', wrap: true]
    Map warning = textBlock(lines ? 'Stage log truncated.' : 'Stage log unavailable.')
    Map block = [type: 'TextBlock', text: '', fontType: 'Monospace', wrap: true]
    int overhead = itemBytes(heading) + itemBytes(warning) + itemBytes(block)
    if (overhead > remaining) {
      break
    }
    int share = remaining.intdiv(sections.size() - i)
    int available = Math.max(share, overhead) - overhead

    List<String> selected = []
    int used = 0
    for (int j = lines.size() - 1; j >= 0; j--) {
      String line = escapeMarkdown(lines[j])
      // Each further line also costs the escaped newline separator.
      int cost = jsonBytes(line) - 2 + (selected ? 2 : 0)
      if (used + cost > available) {
        break
      }
      selected.add(0, line)
      used += cost
    }

    items << heading
    remaining -= itemBytes(heading)
    if (!lines || section.truncated || selected.size() < lines.size()) {
      items << warning
      remaining -= itemBytes(warning)
    }
    if (selected) {
      block.text = selected.join('\n')
      items << block
      remaining -= itemBytes(block)
    }
    shown++
  }
  int notShown = omitted + sections.size() - shown
  if (notShown > 0) {
    items << textBlock('Failed stages omitted: ' + notShown + '.')
  }
  return items
}

@NonCPS
private static Map textBlock(String text) {
  return [type: 'TextBlock', text: text, wrap: true]
}

// Serialized size of an item inside the items array, including its separating comma.
@NonCPS
private static int itemBytes(Map item) {
  return jsonBytes(item) + 1
}

@NonCPS
private static int jsonBytes(def value) {
  return utf8Length(JsonOutput.toJson(value))
}

@NonCPS
private static int utf8Length(String text) {
  return text.getBytes(StandardCharsets.UTF_8).length
}

@NonCPS
private static String escapeMarkdown(String text) {
  return text.replaceAll(/[\\`*_\[\]<>]/) { '\\' + it }
}

private String formatCard(String title, String color, List<Map> resultItems) {
  def helper = new JenkinsHelper()
  def titleFormated = "${helper.getProjectName()} (#${helper.getBuildNumber()}) - ${title.trim()}"
  def items = [[
    type: 'TextBlock',
    text: titleFormated,
    weight: 'Bolder',
    size: 'Large'
  ]]
  items.addAll(resultItems)
  items << [
    type: 'ActionSet',
    actions: [[
      type: 'Action.OpenUrl',
      title: 'View Job',
      url: helper.getAbsoluteUrl()
    ]]
  ]

  return JsonOutput.toJson([
    type: 'message',
    attachments: [[
      contentType: 'application/vnd.microsoft.card.adaptive',
      content: [
        type: 'AdaptiveCard',
        version: '1.4',
        '$schema': 'http://adaptivecards.io/schemas/adaptive-card.json',
        msteams: [width: 'Full'],
        body: [[
          type: 'Container',
          style: color,
          items: items
        ]]
      ]
    ]]
  ])
}
