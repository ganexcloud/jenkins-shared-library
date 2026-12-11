## Jenkins Shared Library

### What is a Shared Library

A [Jenkins shared library](https://www.jenkins.io/doc/book/pipeline/shared-libraries/) is a collection of independent Groovy scripts which you pull into your Jenkinsfile at runtime.

The best part is, the Shared Library can be stored in a Git repository. It can be versioned, tagged, etc.

### Prerequisites

[Jenkins 2.277+](https://hub.docker.com/r/jenkins/jenkins/tags/?page=1&ordering=last_updated)

Pipeline Shared Libraries plugin

Other plugins may be required for specific library calls (i.e. AWS, Docker, Slack)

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

On a failed build, the card includes up to the requested number of console lines per
failed stage (maximum 100). The value may also be a numeric string, such as a string
build parameter. For a named stage inside `parallel`, it shows the full stage path and
that stage's own output. Use `notifyResult()` to disable log collection.

What the card shows:

- The output of the failed stage up to the step that failed. Output written after the
  failure, such as the stage `post` section, and output of other `parallel` branches
  are left out.
- Stages failed by `catchError(stageResult: 'FAILURE')` are included. If the build
  failed but no failed stage can be identified, the card says so and shows the last
  failed step, when there is one.
- Lines starting with `[Pipeline]`, blank lines and terminal colour codes are removed.
  Lines longer than 1,000 characters are shortened. The card is limited to 24 KiB and
  to 4 stages; the card says when logs were shortened, omitted or unavailable.
- Output that a command writes to a file instead of the console (for example
  `cmd > /tmp/out.log 2>&1`) is not in the Jenkins log, so it cannot appear in the card.

Requirements and limits:

- The library must be configured as a trusted global library.
- Log collection needs Pipeline: API (`workflow-api`) 1398.v67030756d3fb_ or newer and
  the default Pipeline log storage. Older versions copy the whole step log into
  controller memory on each read, so collection is skipped there and the card shows a
  note. The basic notification works on any version.
- Collection reads only the end of each step log. Per build it reads about 10 step logs
  and 256 KiB, shared between the failed stages, and stops after 3 seconds. Each step
  log read scans the build's log index, so builds with very large logs may show fewer
  lines.

Sensitive data:

Jenkins masks only the credentials bound with `withCredentials`. Before the lines are
sent, the library also masks common credential formats: passwords and tokens in
`name=value` or JSON pairs (including names such as `DB_PASS`), `name`/`value` pairs
such as Kubernetes `env` lists, `Authorization` headers, credentials in URLs,
`-u user:password`, `-p` values of `login`, `mysql` and `sshpass` commands, `-storepass`,
`-keypass` and `-pass` values, `redis-cli -a`, `aws configure set`, JWTs, AWS access key
IDs, private key blocks, GitHub, GitLab, Slack, Google, Stripe, Supabase, Docker Hub,
OpenAI and SendGrid tokens, and long opaque values. This filter cannot recognise every secret a command can
print. Enable the option only for jobs whose output may be shared with everyone in the
Teams channel.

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
