package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import hudson.model.Result
import java.nio.charset.StandardCharsets
import org.jenkinsci.plugins.pipeline.StageStatus
import org.jenkinsci.plugins.pipeline.SyntheticStage
import org.jenkinsci.plugins.workflow.actions.ErrorAction
import org.jenkinsci.plugins.workflow.actions.LogAction
import org.jenkinsci.plugins.workflow.actions.TagsAction
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode
import org.jenkinsci.plugins.workflow.graph.BlockEndNode
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.jenkinsci.plugins.workflow.support.steps.StageStep

class StageFailureLogs {
  @NonCPS
  List<Map> collect(def build, int maxLines) {
    def execution = build.rawBuild?.getExecution()
    if (execution == null) {
      return []
    }

    def scanner = new DepthFirstScanner()
    scanner.setup(execution.currentHeads)
    def nodes = scanner.toList().sort { it.id.toBigInteger() }
    Map<String, Map> failed = [:]

    for (def node : nodes) {
      if (!(node instanceof BlockEndNode) || !isStage(node.startNode)) {
        continue
      }
      def error = node.error?.error
      if (error == null || (error instanceof FlowInterruptedException && error.result == Result.ABORTED)) {
        continue
      }
      def origin = ErrorAction.findOrigin(error, execution)
      def path = origin == null ? [] : stagePath(origin)
      if (path && path[0].id == node.startNode.id) {
        failed.putIfAbsent(path[0].id, [
          path: path.reverse().collect { it.displayName }.join(' → '),
          tail: new LogTail(maxLines)
        ])
      }
    }
    if (!failed) {
      return []
    }

    for (def node : nodes) {
      def stage = isStage(node) ? node : node.iterateEnclosingBlocks().find { isStage(it) }
      def section = failed[stage?.id]
      if (section == null || section.unavailable) {
        continue
      }
      try {
        def log = node.getAction(LogAction)?.logText
        if (log != null) {
          log.writeLogTo(0L, section.tail)
          section.tail.finishLine()
        }
      } catch (IOException ignored) {
        section.tail = null
        section.unavailable = true
      }
    }
    return failed.values().collect { section ->
      [path: section.path, lines: section.unavailable ? [] : section.tail.lines(),
       truncated: !section.unavailable && section.tail.truncated]
    }
  }

  @NonCPS
  private static List stagePath(def origin) {
    def start = origin instanceof BlockEndNode ? origin.startNode : origin
    List path = []
    if (isStage(start)) {
      path << start
    }
    path.addAll(start.iterateEnclosingBlocks().findAll { isStage(it) })
    return path
  }

  @NonCPS
  private static boolean isStage(def node) {
    if (!(node instanceof StepStartNode) || !node.isBody() ||
        !(node.descriptor instanceof StageStep.DescriptorImpl)) {
      return false
    }
    def tags = node.getAction(TagsAction)
    return tags?.getTagValue(SyntheticStage.TAG_NAME) == null &&
           !tags?.getTagValue(StageStatus.TAG_NAME)?.startsWith('SKIPPED_')
  }

  private static class LogTail extends OutputStream {
    private final int maxLines
    private final ByteArrayOutputStream line = new ByteArrayOutputStream()
    private final Deque<byte[]> tail = new ArrayDeque<>()
    private int bytes
    private boolean oversized
    boolean truncated

    LogTail(int maxLines) {
      this.maxLines = maxLines
    }

    @Override
    @NonCPS
    void write(int value) {
      if ((value & 0xff) == 10) {
        appendLine()
      } else if (line.size() < MSTeamsFormatter.MAX_FAILURE_CARD_BYTES) {
        line.write(value)
      } else {
        oversized = true
      }
    }

    @NonCPS
    void finishLine() {
      if (line.size() > 0) {
        appendLine()
      }
    }

    @NonCPS
    private void appendLine() {
      if (oversized) {
        tail.clear()
        bytes = 0
        truncated = true
      } else {
        byte[] value = line.toByteArray()
        tail.addLast(value)
        bytes += value.length
        if (tail.size() > maxLines) {
          bytes -= tail.removeFirst().length
        }
        while (bytes > MSTeamsFormatter.MAX_FAILURE_CARD_BYTES) {
          bytes -= tail.removeFirst().length
          truncated = true
        }
      }
      line.reset()
      oversized = false
    }

    @NonCPS
    List<String> lines() {
      return tail.collect { byte[] value ->
        new String(value, StandardCharsets.UTF_8).replaceFirst(/\r$/, '')
      }
    }
  }
}
