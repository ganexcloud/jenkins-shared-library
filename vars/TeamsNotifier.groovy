#!/usr/bin/env groovy

package org.ganex.jenkins.msteams

void notifyStart() {
  JenkinsHelper helper = new JenkinsHelper()
  MSTeamsFormatter formatter = new MSTeamsFormatter()
  MSTeamsSender sender = new MSTeamsSender()
  JenkinsStatus status = new JenkinsStatus()

  def user = helper.getBuildUser()
  def result = "UNSTABLE"
  def message = formatter.formatMessageSimple "Build started by ${user}..."
  sender.sendWebhook(this, message)
}


//void notifyError(Throwable err) {
//  def formatter = new MSTeamsFormatter()
//  def sender = new MSTeamsSender()
//  def result = currentBuild.currentResult
//
//  def title = formatter.formatTitle "An error occurred :interrobang:"
//  def message = formatter.formatMessage err.message
//  def url = helper.getAbsoluteUrl()
//
//  sender.send title, message, result, url
//}

boolean shouldNotNotifySuccess(statusMessage) {
  Config config = new Config()
  return statusMessage == 'Success' && !config.getNotifySuccess()
}

void notifyResult() {
  notifyResult([:])
}

void notifyResult(Map options) {
  JenkinsHelper helper = new JenkinsHelper()
  JenkinsStatus status = new JenkinsStatus()
  MSTeamsFormatter formatter = new MSTeamsFormatter()
  MSTeamsSender sender = new MSTeamsSender()
  Config config = new Config()

  def statusMessage = status.getStatusMessage()
  if(shouldNotNotifySuccess(statusMessage)) {
    println("DiscordNotifier - No notification will be send for SUCCESS result")
    return
  }
  def result = helper.getCurrentStatus()
  def duration = helper.getDuration()
  List<Map> changes = []
  if(config.getChangeList()) changes = helper.getChanges()
  String testSummary = null
  if (config.getTestSummary()) {
    JenkinsTestsSummary jenkinsTestsSummary = new JenkinsTestsSummary()
    testSummary = jenkinsTestsSummary.getTestSummary()
  }

  def message = formatter.formatMessage "${statusMessage} after ${duration}", changes, testSummary
  int logLines = failureLogLineCount(options?.failureLogLines)
  if (result == 'FAILURE' && logLines > 0) {
    Map logs = collectFailureLogs(currentBuild, logLines)
    if (logs.error) {
      echo "Teams notification could not collect stage failure logs (${logs.error})"
    }
    try {
      message = formatter.formatFailureLogs("${statusMessage} after ${duration}", changes, testSummary, logs)
    } catch (InterruptedException interrupted) {
      throw interrupted
    } catch (Exception ignored) {
      echo 'Teams notification could not format stage failure logs'
    }
  }
  sender.sendWebhook(this, message)
}

// Loads the collector by name: if it cannot be compiled or run on this controller,
// the card is still sent, with a note instead of the logs.
@com.cloudbees.groovy.cps.NonCPS
private Map collectFailureLogs(def build, int maxLines) {
  try {
    def collector = getClass().getClassLoader().loadClass('org.ganex.jenkins.msteams.StageFailureLogs')
    return collector.newInstance().collect(build, maxLines)
  } catch (InterruptedException | InterruptedIOException | java.nio.channels.ClosedByInterruptException interrupted) {
    throw interrupted
  } catch (Exception | LinkageError | StackOverflowError failure) {
    return [sections: [], omitted: 0, note: 'Stage logs not collected: unexpected error.',
            error: failure.getClass().getName()]
  }
}

// Accepts a whole number, also as text (for example a string build parameter). Zero, a
// negative number or no value disables collection; any other value is reported in the log.
private int failureLogLineCount(def value) {
  if (value == null) {
    return 0
  }
  def number = value
  if (value instanceof CharSequence && value.toString().trim() ==~ /-?\d{1,9}/) {
    number = value.toString().trim().toInteger()
  }
  if (!(number instanceof Integer || number instanceof Long || number instanceof BigInteger ||
        number instanceof Short || number instanceof Byte)) {
    echo "Teams notification ignored failureLogLines '${value}': use a whole number from 1 to 100"
    return 0
  }
  if (number <= 0) {
    return 0
  }
  return number > 100 ? 100 : number.intValue()
}

void notifyResultFull() {
  env.TEST_SUMMARY = true
  env.CHANGE_LIST = true
  env.NOTIFY_SUCCESS = true
  notifyResult()
}
