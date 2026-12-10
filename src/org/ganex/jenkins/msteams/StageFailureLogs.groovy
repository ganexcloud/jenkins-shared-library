package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import hudson.model.Result
import hudson.util.VersionNumber
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.actions.ErrorAction
import org.jenkinsci.plugins.workflow.actions.LogAction
import org.jenkinsci.plugins.workflow.actions.ThreadNameAction
import org.jenkinsci.plugins.workflow.actions.TagsAction
import org.jenkinsci.plugins.workflow.actions.WarningAction
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner
import org.jenkinsci.plugins.workflow.graph.BlockEndNode
import org.jenkinsci.plugins.workflow.log.FileLogStorage
import org.jenkinsci.plugins.workflow.log.LogStorage
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException
import org.jenkinsci.plugins.workflow.support.actions.LogStorageAction

class StageFailureLogs {
  private static final int MAX_NODES = 5000
  private static final int MAX_SECTIONS = 4
  private static final int MAX_READS = 12
  private static final int STEP_BYTES = 64 * 1024
  private static final int TOTAL_BYTES = 256 * 1024
  private static final String STREAMING_WORKFLOW_API = '1398.v67030756d3fb_'

  @NonCPS
  Map collect(def build, int maxLines) {
    long deadline = System.nanoTime() + 2_000_000_000L
    def execution = build.rawBuild?.getExecution()
    def version = Jenkins.get().pluginManager.getPlugin('workflow-api')?.versionNumber
    if (execution == null || version == null ||
        version.isOlderThan(new VersionNumber(STREAMING_WORKFLOW_API)) ||
        !usesFileLogStorage(execution.owner)) {
      return [sections: [], omitted: false]
    }

    def nodes = new LinkedHashMap()
    def pending = new ArrayDeque(execution.currentHeads)
    while (!pending.isEmpty()) {
      if (expired(deadline)) {
        return [sections: [], omitted: true]
      }
      def node = pending.removeFirst()
      if (!nodes.containsKey(node.id)) {
        if (nodes.size() == MAX_NODES) {
          return [sections: [], omitted: true]
        }
        nodes[node.id] = node
        pending.addAll(node.parents)
      }
    }

    def ordered = nodes.values().sort { a, b -> a.id.toBigInteger() <=> b.id.toBigInteger() }
    def errors = []
    def failures = [:]
    def warnings = [:]
    for (def node : ordered) {
      if (expired(deadline)) {
        return [sections: [], omitted: true]
      }
      def error = node.error?.error
      if (error instanceof FlowInterruptedException && error.result == Result.ABORTED) {
        continue
      }
      if (error != null) {
        errors << [node: node, error: error]
      }
      if (node instanceof BlockEndNode && isStage(node.startNode)) {
        def start = node.startNode
        if (error != null || tag(start, 'STAGE_STATUS') == 'FAILED_AND_CONTINUED') {
          failures[start.id] = [stage: start, error: error]
        }
      }
      if (node.getPersistentAction(WarningAction)?.result == Result.FAILURE) {
        def stage = stagePath(node).find()
        if (stage != null) {
          warnings[stage.id] = [stage: stage, warning: node]
        }
      }
    }
    warnings.each { id, warning ->
      if (!failures.containsKey(id) || failures[id].error == null) {
        failures[id] = warning
      }
    }

    def sections = []
    boolean omitted = failures.size() > MAX_SECTIONS
    int reads = 0
    int remainingBytes = TOTAL_BYTES
    for (def failure : failures.values().take(MAX_SECTIONS)) {
      if (expired(deadline)) {
        omitted = true
        break
      }
      def stage = failure.stage
      def path = stagePath(stage).reverse().collect { it.displayName }.join(' → ')
      def origin = failure.warning
      boolean propagated = false
      boolean truncated = false
      if (failure.error != null) {
        for (def candidate : errors) {
          if (expired(deadline)) {
            truncated = true
            break
          }
          if (ErrorAction.equals(failure.error, candidate.error)) {
            // This may be a parent stage receiving a propagated error from a child.
            def pathToOrigin = stagePath(candidate.node)
            if (pathToOrigin.find()?.id == stage.id) {
              origin = candidate.node
            } else {
              propagated = pathToOrigin.any { it.id == stage.id }
            }
            break
          }
        }
        if (propagated) {
          continue
        }
      } else if (failure.warning != null) {
        // catchError records the warning on its start node. Look for a failure in its body.
        for (def candidate : errors.reverse()) {
          if (expired(deadline)) {
            truncated = true
            break
          }
          if (sameStage(candidate.node, stage) &&
              candidate.node.iterateEnclosingBlocks().any { it.id == failure.warning.id }) {
            origin = candidate.node
            break
          }
        }
      }

      def lines = []
      for (def node = origin; node != null && sameStage(node, stage); ) {
        if (expired(deadline) || reads >= MAX_READS || remainingBytes == 0) {
          truncated = true
          break
        }
        def action = node.getAction(LogAction)
        if (action?.class == LogStorageAction) {
          int allowance = Math.min(STEP_BYTES, remainingBytes)
          reads++
          try {
            def log = action.logText
            long size = log.length()
            remainingBytes -= (int) Math.min((long) allowance, size)
            long offset = Math.max(0L, size - allowance)
            def output = new Window(allowance, deadline)
            log.writeLogTo(offset, output)
            def cleaned = FailureLogText.lines(output.toString(StandardCharsets.UTF_8.name()), offset > 0)
            truncated |= offset > 0 || cleaned.truncated
            lines.addAll(0, cleaned.lines)
            if (lines.size() >= maxLines) {
              lines = lines.takeRight(maxLines)
              break
            }
          } catch (SocketTimeoutException ignored) {
            truncated = true
            break
          } catch (InterruptedIOException | ClosedByInterruptException interrupted) {
            throw interrupted
          } catch (IOException ignored) {
            truncated = true
            break
          }
        }
        // Never traverse a fan-in or cross from a parallel branch to its siblings.
        if (node.id == stage.id || node.parents.size() != 1 ||
            node.getPersistentAction(ThreadNameAction) != null ||
            (node instanceof BlockEndNode && node.startNode.id == stage.id)) {
          break
        }
        node = node.parents[0]
      }
      sections << [path: FailureLogText.label(path), lines: lines, truncated: truncated]
    }
    return [sections: sections, omitted: omitted]
  }

  @NonCPS
  private static boolean usesFileLogStorage(FlowExecutionOwner owner) {
    // Groovy 2.4 can generate an invalid call site for a Java interface static method.
    def storage = LogStorage.getMethod('of', FlowExecutionOwner).invoke(null, owner)
    return storage instanceof FileLogStorage
  }

  @NonCPS
  private static boolean sameStage(def node, def stage) {
    return stagePath(node).find()?.id == stage.id
  }

  @NonCPS
  private static List stagePath(def node) {
    def start = node instanceof BlockEndNode ? node.startNode : node
    def path = isStage(start) ? [start] : []
    path.addAll(start.iterateEnclosingBlocks().findAll { isStage(it) })
    return path
  }

  @NonCPS
  private static boolean isStage(def node) {
    return node instanceof StepStartNode && node.isBody() &&
      node.descriptor?.functionName == 'stage' &&
      !tag(node, 'STAGE_STATUS')?.startsWith('SKIPPED_')
  }

  @NonCPS
  private static String tag(def node, String name) {
    return node.getPersistentAction(TagsAction)?.getTagValue(name)
  }

  @NonCPS
  private static boolean expired(long deadline) {
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException('Stage log collection interrupted')
    }
    return System.nanoTime() - deadline >= 0
  }

  private static class Window extends ByteArrayOutputStream {
    private final int limit
    private final long deadline

    Window(int limit, long deadline) {
      super(limit)
      this.limit = limit
      this.deadline = deadline
    }

    @Override
    @NonCPS
    void write(int value) {
      check(1)
      super.write(value)
    }

    @Override
    @NonCPS
    void write(byte[] buffer, int offset, int length) {
      check(length)
      super.write(buffer, offset, length)
    }

    @NonCPS
    private void check(int length) {
      if (StageFailureLogs.expired(deadline) || length > limit - size()) {
        throw new IOException('Stage log window exhausted')
      }
    }
  }
}
