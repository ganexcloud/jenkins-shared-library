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

String formatFailureLogs(String title, List<Map> resultItems, String testSummary, List<Map> sections) {
  if (!sections) {
    return null
  }
  String payload = formatMessage(title, resultItems + failureLogItems(sections), testSummary)
  while (payload.getBytes(StandardCharsets.UTF_8).length > MAX_FAILURE_CARD_BYTES) {
    if (!trimOldestLine(sections)) {
      return null
    }
    payload = formatMessage(title, resultItems + failureLogItems(sections), testSummary)
  }
  return payload
}

@NonCPS
private static boolean trimOldestLine(List<Map> sections) {
  def section = sections.max { it.lines.size() }
  if (!section.lines) {
    return false
  }
  section.lines.remove(0)
  section.truncated = true
  return true
}

@NonCPS
private static List<Map> failureLogItems(List<Map> sections) {
  List<Map> items = []
  for (def section : sections) {
    items << [type: 'TextBlock', text: escapeMarkdown(section.path), weight: 'Bolder', wrap: true]
    if (section.truncated || !section.lines) {
      def note = section.truncated ? 'Stage log truncated.' : 'Stage log unavailable.'
      items << [type: 'TextBlock', text: note, wrap: true]
    }
    if (section.lines) {
      items << [type: 'TextBlock', text: section.lines.collect { escapeMarkdown(it) }.join('\n'),
                fontType: 'Monospace', wrap: true]
    }
  }
  return items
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
