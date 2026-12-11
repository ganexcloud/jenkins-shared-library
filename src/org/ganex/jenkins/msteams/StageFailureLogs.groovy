package org.ganex.jenkins.msteams

import com.cloudbees.groovy.cps.NonCPS
import hudson.model.Result
import hudson.util.VersionNumber
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets
import jenkins.model.Jenkins
import org.jenkinsci.plugins.workflow.actions.ErrorAction
import org.jenkinsci.plugins.workflow.actions.LogAction
import org.jenkinsci.plugins.workflow.actions.TagsAction
import org.jenkinsci.plugins.workflow.actions.ThreadNameAction
import org.jenkinsci.plugins.workflow.actions.WarningAction
import org.jenkinsci.plugins.workflow.cps.nodes.StepStartNode
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner
import org.jenkinsci.plugins.workflow.graph.BlockEndNode
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner
import org.jenkinsci.plugins.workflow.log.FileLogStorage
import org.jenkinsci.plugins.workflow.log.LogStorage
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

/**
 * Collects the last console lines of the stages that failed the build.
 *
 * Only classes from Jenkins core and the base Pipeline plugins are imported, so a controller
 * without Declarative or the stage tags plugin can still load the library. The notifier loads
 * this class by name, so a compile error here cannot break the basic notification.
 *
 * Every read is bounded: it never reads a step log from the start, and it stops at the line,
 * step, byte and time limits below.
 */
class StageFailureLogs {
  // Older workflow-api copies the whole step log into controller memory on each read.
  static final String MIN_WORKFLOW_API = '1398.v67030756d3fb_'
  static final int MAX_SECTIONS = 4
  private static final int MAX_NODES = 50000
  private static final int MAX_WALK = 2000
  private static final int MAX_READS = 10
  private static final int STEP_TAIL_BYTES = 64 * 1024
  private static final int TOTAL_BYTES = 256 * 1024
  private static final long TIME_BUDGET_NANOS = 3000000000L

  static final String NOT_IDENTIFIED = 'Failed stage not identified. See the build log.'
  static final String LAST_FAILED_STEP = 'Failed stage not identified. Showing the last failed step.'

  /**
   * @return [sections: List<Map>, omitted: int, note: String or null]. Each section is
   *         [path: String, lines: List<String>, truncated: boolean].
   */
  @NonCPS
  Map collect(def build, int maxLines) {
    long deadline = System.nanoTime() + TIME_BUDGET_NANOS
    def execution = build.rawBuild?.getExecution()
    if (execution == null) {
      return result([], 0, 'Stage logs not collected: Pipeline execution not found.')
    }
    String unsupported = unsupportedReason(execution)
    if (unsupported != null) {
      return result([], 0, 'Stage logs not collected: ' + unsupported + '.')
    }
    List nodes = graph(execution, deadline)
    if (nodes == null) {
      return result([], 0, 'Stage logs not collected: the Pipeline graph is too large.')
    }

    List errorNodes = []
    List carriers = []
    Map<String, Map> failed = [:]
    for (def node : nodes) {
      def error = failure(node)
      if (error != null) {
        carriers << node
      }
      if (node instanceof BlockEndNode) {
        if (error != null && isStage(node.startNode)) {
          failed[node.startNode.id] = [stage: node.startNode, end: node, error: error]
        }
      } else if (error != null) {
        errorNodes << node
      }
      // catchError and warnError mark the step instead of failing the stage block.
      def warning = node.getPersistentAction(WarningAction)
      if (warning != null && warning.result.isWorseOrEqualTo(Result.FAILURE)) {
        def stage = innermostStage(node)
        if (stage != null && !failed.containsKey(stage.id)) {
          failed[stage.id] = [stage: stage, warning: node]
        }
      }
    }

    if (failed.isEmpty()) {
      return lastFailedStep(errorNodes, maxLines, deadline)
    }

    // A parent stage that only propagated a child failure is not reported separately.
    Set<String> parents = new HashSet<String>()
    for (Map entry : failed.values()) {
      for (def block : entry.stage.iterateEnclosingBlocks()) {
        if (isStage(block)) {
          parents << block.id
        }
      }
    }
    List<Map> entries = failed.values().findAll { !parents.contains(it.stage.id) }
      .sort { a, b -> idOf(a.stage) <=> idOf(b.stage) }

    List<Map> shown = entries.take(MAX_SECTIONS)
    List sections = []
    int readsLeft = MAX_READS
    int bytesLeft = TOTAL_BYTES
    for (int i = 0; i < shown.size(); i++) {
      Map entry = shown[i]
      // Each stage gets an equal share of what is left, and always enough for its failed step.
      int sectionsLeft = shown.size() - i
      Map budget = [reads: Math.max(1, readsLeft.intdiv(sectionsLeft)),
                    bytes: Math.max(STEP_TAIL_BYTES, bytesLeft.intdiv(sectionsLeft))]
      int reads = budget.reads
      int bytes = budget.bytes
      // Without a failed step, read back from the end of the stage, or from the warning. A
      // catchError body end only logs the caught stack trace, so reading starts before it.
      def start = origin(entry, errorNodes, carriers) ?: entry.end ?:
        (entry.warning instanceof BlockEndNode ? entry.warning.parents.find() : entry.warning)
      Map collected = start == null ? [lines: [], truncated: false] :
        tail(start, entry.stage, maxLines, budget, deadline)
      readsLeft -= reads - (int) budget.reads
      bytesLeft -= bytes - (int) budget.bytes
      sections << [path: stagePath(entry.stage), lines: collected.lines, truncated: collected.truncated]
    }
    return result(sections, Math.max(0, entries.size() - MAX_SECTIONS), null)
  }

  @NonCPS
  private static Map lastFailedStep(List errorNodes, int maxLines, long deadline) {
    if (errorNodes.isEmpty()) {
      return result([], 0, NOT_IDENTIFIED)
    }
    def last = errorNodes.max { idOf(it) }
    def stage = innermostStage(last)
    Map collected = tail(last, stage, maxLines, [bytes: TOTAL_BYTES, reads: MAX_READS], deadline)
    String path = stage == null ? 'Pipeline' : stagePath(stage)
    return result([[path: path, lines: collected.lines, truncated: collected.truncated]], 0, LAST_FAILED_STEP)
  }

  /**
   * Picks the node where the stage failure was raised. Output written after it, such as the
   * stage post section, is not part of the tail.
   */
  @NonCPS
  private static def origin(Map entry, List errorNodes, List carriers) {
    if (entry.error != null) {
      // The error travels from where it was raised to the stage end, and every block it leaves
      // records it. The first node with this error is where it was raised: a failed step, or the
      // end of a wrapper step such as withCredentials that failed itself. Matching by error
      // identity keeps a later step with an equal message, such as a failed post step, out.
      def raised = carriers.findAll { node ->
        node.id != entry.end.id && innermostStage(node)?.id == entry.stage.id &&
          sameError(failure(node), entry.error)
      }
      return raised ? raised.min { idOf(it) } : null
    }
    // catchError records the warning on the end node of its body.
    def scope = entry.warning instanceof BlockEndNode ? entry.warning.startNode : entry.warning
    String scopeId = scope.id
    def candidates = errorNodes.findAll { node ->
      node.iterateEnclosingBlocks().any { it.id == scopeId }
    }
    return candidates ? candidates.max { idOf(it) } : null
  }

  /**
   * Reads backwards from the given node until the stage start, a parallel branch start,
   * a join of several branches, or a limit. Only the end of each step log is read.
   */
  @NonCPS
  private static Map tail(def from, def stage, int maxLines, Map budget, long deadline) {
    List<String> lines = []
    boolean truncated = false
    int visited = 0
    def node = from
    while (node != null && node.id != stage?.id) {
      if (lines.size() >= maxLines) {
        break
      }
      if (expired(deadline) || visited >= MAX_WALK || budget.reads <= 0 || budget.bytes <= 0) {
        truncated = true
        break
      }
      visited++
      def action = node.getAction(LogAction)
      if (action != null) {
        budget.reads--
        Map chunk
        try {
          chunk = readTail(action.logText, Math.min(STEP_TAIL_BYTES, (int) budget.bytes))
        } catch (InterruptedIOException | ClosedByInterruptException interrupted) {
          throw interrupted
        } catch (IOException ignored) {
          truncated = true
          break
        }
        budget.bytes -= chunk.bytes
        Map cleaned = FailureLogText.lines(chunk.text, chunk.partial)
        truncated = truncated || cleaned.truncated
        lines.addAll(0, cleaned.lines)
        // Earlier output of this step was skipped, so earlier steps would leave a gap.
        if (chunk.partial) {
          truncated = truncated || lines.size() < maxLines
          break
        }
      }
      if (node.getPersistentAction(ThreadNameAction) != null || node.parents.size() != 1) {
        break
      }
      node = node.parents[0]
    }
    if (lines.size() > maxLines) {
      lines = new ArrayList<String>(lines.subList(lines.size() - maxLines, lines.size()))
    }
    return [lines: lines, truncated: truncated]
  }

  @NonCPS
  private static Map readTail(def logText, int limit) {
    long size = logText.length()
    long offset = Math.max(0L, size - limit)
    def buffer = new BoundedBuffer(limit)
    logText.writeLogTo(offset, buffer)
    return [text: new String(buffer.toByteArray(), StandardCharsets.UTF_8), partial: offset > 0,
            bytes: (int) Math.min(size, (long) limit)]
  }

  @NonCPS
  private static List graph(def execution, long deadline) {
    def scanner = new DepthFirstScanner()
    scanner.setup(execution.currentHeads)
    List nodes = []
    for (def node : scanner) {
      if (nodes.size() >= MAX_NODES || expired(deadline)) {
        return null
      }
      nodes << node
    }
    return nodes.sort { a, b -> idOf(a) <=> idOf(b) }
  }

  @NonCPS
  private static String unsupportedReason(def execution) {
    def plugin = Jenkins.get().pluginManager.getPlugin('workflow-api')
    if (plugin == null || plugin.versionNumber.isOlderThan(new VersionNumber(MIN_WORKFLOW_API))) {
      return 'requires the Pipeline: API plugin (workflow-api) ' + MIN_WORKFLOW_API + ' or newer'
    }
    // Groovy 2.4 can generate an invalid call site for a static method of a Java interface.
    def storage = LogStorage.getMethod('of', FlowExecutionOwner).invoke(null, execution.owner)
    if (!(storage instanceof FileLogStorage)) {
      return 'only the default Pipeline log storage is supported'
    }
    return null
  }

  @NonCPS
  private static Throwable failure(def node) {
    Throwable error = node.getPersistentAction(ErrorAction)?.error
    if (error instanceof FlowInterruptedException && error.result != Result.FAILURE) {
      return null
    }
    return error
  }

  @NonCPS
  private static boolean sameError(Throwable a, Throwable b) {
    if (a == null || b == null) {
      return false
    }
    // Compares the error identity that workflow-api attaches to each error; it survives restarts.
    try {
      return ErrorAction.equals(a, b)
    } catch (MissingMethodException ignored) {
      return a.is(b)
    }
  }

  @NonCPS
  private static def innermostStage(def node) {
    def start = node instanceof BlockEndNode ? node.startNode : node
    if (isStage(start)) {
      return start
    }
    return start.iterateEnclosingBlocks().find { isStage(it) }
  }

  @NonCPS
  private static String stagePath(def stage) {
    List names = [stage.displayName]
    for (def block : stage.iterateEnclosingBlocks()) {
      if (isStage(block)) {
        names.add(0, block.displayName)
      }
    }
    return names.collect { String.valueOf(it).replaceAll(/[\r\n]+/, ' ') }.join(' \u2192 ')
  }

  // Skipped stages are tagged by Declarative. The tag is read by name to avoid a plugin import.
  @NonCPS
  private static boolean isStage(def node) {
    if (!(node instanceof StepStartNode) || !node.isBody() || node.descriptor?.functionName != 'stage') {
      return false
    }
    String status = node.getPersistentAction(TagsAction)?.getTagValue('STAGE_STATUS')
    return !(status?.startsWith('SKIPPED_'))
  }

  @NonCPS
  private static long idOf(def node) {
    return Long.parseLong(node.id)
  }

  @NonCPS
  private static boolean expired(long deadline) {
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException('Stage log collection interrupted')
    }
    return System.nanoTime() - deadline >= 0
  }

  @NonCPS
  private static Map result(List sections, int omitted, String note) {
    return [sections: sections, omitted: omitted, note: note]
  }

  /** Keeps at most {@code limit} bytes; anything beyond is ignored. */
  private static class BoundedBuffer extends ByteArrayOutputStream {
    private final int limit

    BoundedBuffer(int limit) {
      super(Math.min(limit, 8192))
      this.limit = limit
    }

    @Override
    @NonCPS
    synchronized void write(int value) {
      if (count < limit) {
        super.write(value)
      }
    }

    @Override
    @NonCPS
    synchronized void write(byte[] bytes, int offset, int length) {
      int allowed = Math.min(length, limit - count)
      if (allowed > 0) {
        super.write(bytes, offset, allowed)
      }
    }
  }
}
