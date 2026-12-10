## Jenkins Shared Library

### What is a Shared Library

A [Jenkins shared library](https://www.jenkins.io/doc/book/pipeline/shared-libraries/) is a collection of independent Groovy scripts which you pull into your Jenkinsfile at runtime.

The best part is, the Shared Library can be stored in a Git repository. It can be versioned, tagged, etc.

### Prerequisites

[Jenkins 2.277+](https://hub.docker.com/r/jenkins/jenkins/tags/?page=1&ordering=last_updated)

Pipeline Shared Libraries plugin

Other plugins may be required for specific library calls (i.e. AWS, Docker, Slack)

The Teams notifier also depends on the Jenkins JUnit plugin for its existing
test summary integration. The webhook sender requires an agent, a workspace,
`sh`, `curl`, and the `TEAMS_WEBHOOK_URL` environment variable.

### Example usage:

#### Use library in a pipeline

To use shared library in a pipeline, you add `@Library('your-library-name')` to the top of your pipeline definition, or Jenkinsfile

```
@Library('pipeline-library-demo')_

stage('Demo') {
 echo 'Hello world'
 sayHello 'Dave'
}
```

**NOTE:** The underscore (\_) is not a typo! You need this underscore if the line immediately after the @Library annotation is not an import statement.

#### Stage to send notification using Slack of build start:

```
stage('Start') {
  steps {
    new SlackNotifier().notifyStart()
  }
}
```

#### Include failed stage logs in the Teams card

In a Declarative Pipeline, pass `failureLogLines` in the final `post` block.

```groovy
post {
  always {
    script {
      new TeamsNotifier().notifyResult(failureLogLines: 30)
    }
  }
}
```

On a failed build, the card shows up to the requested number of lines per failed
stage (maximum 100), prioritizing output from the failed step. It can show up to
four stages. Collection is limited to 12 step logs, 64 KiB per step, 256 KiB per
build and a cooperative two-second deadline. Each output line is limited to
2 KiB and the enriched card to 24 KiB, including its existing content. For
unavailable or ambiguous logs, use the build link on the card. Use
`notifyResult()` to disable collection.

This option uses the trusted Pipeline library's access to the current build.
For log collection it requires the built-in file log storage and Pipeline API
(`workflow-api`) 1398.v67030756d3fb_ or newer. An unsupported controller still
sends the basic notification; the existing JUnit dependency still applies.
The library must be configured as a trusted global library. A failure before
Pipeline execution can prevent `post` from running; loss of the agent or
workspace can prevent delivery even when `post` starts. The sender writes
`.teams-notification-payload.json` temporarily in the workspace. Do not archive
this file; it may remain if the agent disappears before cleanup.

Common credential patterns are masked before delivery. This filter cannot
identify every secret or other sensitive value in arbitrary output. Enable the
option only for jobs whose output may be shared with the Teams channel's
audience. The build link continues to require Jenkins access.

Run the isolated regression checks with
`groovy test/teams-failure-logs.groovy .`. The checks use synthetic values and do
not contact Jenkins or Teams.

#### Stage to send notification to Squadcast of build result:

```
stage('Start') {
  steps {
    squadcastNotifier()
  }
}
```

#### Stage to run Trivy security scan using the shared helper:

```
stage('Security Scan') {
  steps {
    container('trivy') {
      script {
        trivySecurityScan(dockerImage: 'app')
      }
    }
  }
}
```

By default, `trivySecurityScan` derives:
- `imageRef` from `AWS_ACCOUNT_ID`, `AWS_REGION`, `ECR_REPO_NAME`, `BUILD_NUMBER` and `dockerImage`
- `dockerfilePath` from `${WORKSPACE}/docker/${dockerImage}`
- `cacheDir` from `${WORKSPACE}/.trivy-cache/${dockerImage}`
- `seedCacheDir` from `${WORKSPACE}/.trivy-cache-global`

Use explicit overrides only when the client does not follow this convention.

#### Stage to download the Trivy database before scans:

```
stage('Initialize') {
  steps {
    container('trivy') {
      script {
        trivyDownloadDb()
      }
    }
  }
}
```

`trivyDownloadDb` now stores the vulnerability DB in `${WORKSPACE}/.trivy-cache-global` by default.
`trivySecurityScan` uses an isolated cache per image and pre-populates it from the global cache when available, which avoids cache corruption when scans run in parallel.

### Note:

:information_source: There is a plan to split `Build` and `Deploy` and use **Jenkins** for building and **Spinnaker** for deploying.

#### References:

- https://github.com/jenkinsci/jenkins
- https://www.jenkins.io/doc/book/pipeline/shared-libraries/
