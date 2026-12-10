import groovy.json.JsonSlurper
import java.nio.charset.StandardCharsets
assert args.length == 1 : 'Pass the shared-library root directory'
def root = new File(args[0])
def stubs = new GroovyClassLoader()
stubs.parseClass('package com.cloudbees.groovy.cps; @interface NonCPS {}')
def config = new org.codehaus.groovy.control.CompilerConfiguration()
config.addCompilationCustomizers(new org.codehaus.groovy.control.customizers.ImportCustomizer()
  .addImports('com.cloudbees.groovy.cps.NonCPS'))
def loader = new GroovyClassLoader(stubs, config)
loader.parseClass('package org.ganex.jenkins.msteams; class JenkinsHelper { String getProjectName() { "test" }; int getBuildNumber() { 2 }; String getAbsoluteUrl() { "https://example.invalid/job/test/2/" } }; class JenkinsStatus { String getStatusColor() { "default" } }')
loader.addClasspath(new File(root, 'src').path)
def sanitizer = loader.loadClass('org.ganex.jenkins.msteams.FailureLogText')
def result = sanitizer.lines('original error\n' + ('ç' * 3000) + '\nAuthorization: Bearer placeholder\n[Pipeline] test\nhttps://user:fake@a.invalid/x?token=xyz\nanother error', false)
assert result.truncated && result.lines[0] == 'original error'
assert result.lines[1].endsWith('…') && result.lines[1].getBytes(StandardCharsets.UTF_8).length <= 2048
assert !result.lines.join('\n').contains('placeholder')
assert !result.lines.join('\n').contains('user:fake')
assert !result.lines.join('\n').contains('xyz')
assert !result.lines.join('\n').contains('[Pipeline]')
assert sanitizer.lines('fragment\ncomplete line\n', true).lines == ['complete line']
assert !sanitizer.lines('fragment\nshortPEMbody\n-----END PRIVATE KEY-----\nsafe\n', true).lines.join('\n').contains('shortPEMbody')
assert !sanitizer.lines('password:\nsynthetic-secret-value\nsafe\n', false).lines.join('\n').contains('synthetic-secret-value')
assert sanitizer.lines('Bearer fake\npassword="fake value"\n{"client_secret":"fake"}\n+ TOKEN=fake\n', false).lines.every { !it.contains('fake') }
def formatter = loader.loadClass('org.ganex.jenkins.msteams.MSTeamsFormatter').newInstance()
def fallback = formatter.formatMessage('Failure', [], null)
assert formatter.formatFailureLogs('Failure', [], null, [], false, fallback).contains('Stage log unavailable')
def complex = ['same'] * 95 + ['real failure']
def sections = (1..6).collect { [path: 'stage ['+it+']', truncated: false, lines: (['[' * 2048] * 60) + complex] }
def formatted = formatter.formatFailureLogs('Failure', [], null, sections, true, fallback)
assert formatted.getBytes(StandardCharsets.UTF_8).length <= 24 * 1024
def oversized = formatter.formatMessage('Failure', [[type: 'TextBlock', text: 'x' * 40000]], null)
def reduced = formatter.formatFailureLogs('Failure', [[type: 'TextBlock', text: 'x' * 40000]], null, [], false, oversized)
assert reduced.getBytes(StandardCharsets.UTF_8).length <= 24 * 1024
assert reduced.contains('Stage log unavailable.')
assert formatted.contains('real failure') && formatted.contains('Some stage logs were omitted.')
assert new JsonSlurper().parseText(formatted).attachments.size() == 1
assert sections[0].lines.size() == 156
println 'Sanitizer, UTF-8, partial window, fallback and serialized card budget passed'
loader.parseClass('package hudson.tasks.test; class AbstractTestResultAction {}')
loader.parseClass('package hudson.model; class Actionable {}')
def notifierType = loader.parseClass(new File(root, 'vars/TeamsNotifier.groovy'))
assert notifierType.getMethod('notifyStart')
assert notifierType.getMethod('notifyResult')
assert notifierType.getMethod('notifyResult', Map)
assert notifierType.getMethod('notifyResultFull')
println 'Legacy entry points compile without optional Pipeline plugin classes'
