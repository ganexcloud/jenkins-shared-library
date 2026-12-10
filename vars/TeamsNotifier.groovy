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
    def logs = [sections: [], omitted: false]
    try {
      logs = collectFailureLogs(currentBuild, logLines)
    } catch (java.net.SocketTimeoutException ignored) {
      echo 'Teams notification could not collect stage failure logs'
    } catch (InterruptedException | InterruptedIOException | java.nio.channels.ClosedByInterruptException interrupted) {
      throw interrupted
    } catch (Exception | LinkageError ignored) {
      echo 'Teams notification could not collect stage failure logs'
    }
    try {
      message = formatter.formatFailureLogs("${statusMessage} after ${duration}",
        changes, testSummary, logs.sections, logs.omitted, message)
    } catch (InterruptedException | InterruptedIOException | java.nio.channels.ClosedByInterruptException interrupted) {
      throw interrupted
    } catch (Exception | LinkageError ignored) {
      echo 'Teams notification could not format stage failure logs'
    }
  }
  sender.sendWebhook(this, message)
}

@com.cloudbees.groovy.cps.NonCPS
private Map collectFailureLogs(def build, int maxLines) {
  // Optional plugin types are resolved only after an opted-in build fails.
  def collector = getClass().getClassLoader().loadClass('org.ganex.jenkins.msteams.StageFailureLogs')
  return collector.newInstance().collect(build, maxLines)
}

private int failureLogLineCount(def value) {
  if (!(value instanceof Integer || value instanceof Long || value instanceof BigInteger ||
        value instanceof Short || value instanceof Byte) || value <= 0) {
    return 0
  }
  return value > 100 ? 100 : value.intValue()
}

void notifyResultFull() {
  env.TEST_SUMMARY = true
  env.CHANGE_LIST = true
  env.NOTIFY_SUCCESS = true
  notifyResult()
}
