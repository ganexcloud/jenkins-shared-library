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

String formatFailureLogs(String title, List<Map> resultItems, String testSummary,
                         List<Map> sections, boolean omitted, String basePayload) {
  def optional = new ArrayList<>(resultItems ?: [])
  String summary = testSummary
  String payload
  while (true) {
    String base = formatMessage(title, optional, summary)
    List<Map> items = failureLogItems(sections, omitted,
      MAX_FAILURE_CARD_BYTES - base.getBytes(StandardCharsets.UTF_8).length)
    payload = items ? formatMessage(title, optional + items, summary) : base
    if (items && payload.getBytes(StandardCharsets.UTF_8).length <= MAX_FAILURE_CARD_BYTES) {
      return payload
    }
    if (optional) {
      optional.remove(optional.size() - 1)
    } else if (summary) {
      summary = null
    } else {
      break
    }
  }
  payload = formatMessage(title, [[type: 'TextBlock', text: 'Stage log unavailable.', wrap: true]], null)
  if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_FAILURE_CARD_BYTES) {
    throw new IllegalStateException('Minimal Teams card exceeds size limit')
  }
  return payload
}

@NonCPS
private static List<Map> failureLogItems(List<Map> sections, boolean omitted, int budget) {
  def unavailable = [type: 'TextBlock', text: 'Stage log unavailable.', wrap: true]
  def shortened = [type: 'TextBlock', text: 'Stage log truncated.', wrap: true]
  def more = [type: 'TextBlock', text: 'Some stage logs were omitted.', wrap: true]
  if (!sections) {
    return itemBytes(unavailable) <= budget ? [unavailable] : []
  }
  if (itemBytes(more) > budget) {
    return itemBytes(unavailable) <= budget ? [unavailable] : []
  }

  // Each inserted item adds its serialized size and one comma to the existing items array.
  int remaining = budget - itemBytes(more)
  List<Map> items = []
  for (def section : sections) {
    def heading = [type: 'TextBlock', text: escapeMarkdown(section.path), weight: 'Bolder', wrap: true]
    def note = section.lines ? shortened : unavailable
    def block = [type: 'TextBlock', text: '', fontType: 'Monospace', wrap: true]
    int overhead = itemBytes(heading) + itemBytes(note)
    if (overhead > remaining) {
      omitted = true
      break
    }

    List<String> selected = []
    int used = itemBytes(block)
    for (String line : section.lines.reverse()) {
      String escaped = escapeMarkdown(line)
      int cost = JsonOutput.toJson(escaped).getBytes(StandardCharsets.UTF_8).length - 2
      if (selected) {
        cost += 2 // JSON escape for the newline separator
      }
      if (overhead + used + cost > remaining) {
        break
      }
      selected << escaped
      used += cost
    }
    items << heading
    remaining -= itemBytes(heading)
    if (section.truncated || selected.size() < section.lines.size() || !selected) {
      items << note
      remaining -= itemBytes(note)
    }
    if (selected) {
      block.text = selected.reverse().join('\n')
      items << block
      remaining -= used
    }
  }
  if (omitted || !items) {
    items << (items ? more : unavailable)
  }
  return items
}

@NonCPS
private static int itemBytes(Map item) {
  return JsonOutput.toJson(item).getBytes(StandardCharsets.UTF_8).length + 1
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
