pipeline {
    agent any

    options {
        buildDiscarder(logRotator(daysToKeepStr: '10', numToKeepStr: '5', artifactNumToKeepStr: '1'))
        timeout(time: 1, unit: 'HOURS')
        disableConcurrentBuilds()
        skipStagesAfterUnstable()
    }

    environment {
        DOCKER_IMAGE = 'kamdigisdocker/payment-service'
        USER_CREDENTIALS= credentials('jenkins-docker')
    }

    stages {
        stage('Select deployment environment') {
            steps {
                script {
                    def branch = env.BRANCH_NAME ?: env.GIT_BRANCH?.replaceFirst('^origin/', '')
                    switch (branch) {
                        case 'integration':
                            env.PAYMENT_PROFILE = 'int'
                            env.VAULT_SECRET_CREDENTIAL_ID = 'payment-service-vault-secret-id'
                            env.VAULT_ROLE_ID = '4198261c-0c8f-92cc-5e7a-0ec4c6cf08de'
                            env.IMAGE_TAG = 'integ'
                            env.VPS_CREDENTIAL_ID = 'integration-vps'
                            env.VPS_IP = '54.38.35.221'
                            break
                        case 'production':
                            env.PAYMENT_PROFILE = 'prod'
                            env.VAULT_ROLE_ID = '5cff77a9-f3ad-8cff-0bfb-b69b2942895c'
                            env.VAULT_SECRET_CREDENTIAL_ID = 'payment-service-prod-vault-secret-id'
                            env.IMAGE_TAG = 'prod'
                            env.VPS_CREDENTIAL_ID = 'production-vps'
                            env.VPS_IP = '51.178.55.238'
                            break
                        default:
                            error('Deployments require the integration or production branch')
                    }
                }
            }
        }

        stage('Build docker image') {
            steps {
                sh 'docker build -t $DOCKER_IMAGE:$IMAGE_TAG .'
            }
        }
        stage('Push docker image') {
            steps {
                script {
                    dir(pwd(tmp: true)) {
                        sh '''
                            set +x
                            set -eu
                            umask 077
                            DOCKER_CONFIG=$(mktemp -d "$PWD/registry.XXXXXXXX")
                            export DOCKER_CONFIG
                            trap 'rm -f -- "$DOCKER_CONFIG/config.json"; rmdir -- "$DOCKER_CONFIG"' EXIT
                            printf '%s' "$USER_CREDENTIALS_PSW" | docker login -u "$USER_CREDENTIALS_USR" --password-stdin docker.io
                            docker push "$DOCKER_IMAGE:$IMAGE_TAG"
                        '''
                    }
                }
            }
        }
        stage('Deploy with isolated Vault secrets') {
            steps {
                script {
                    withCredentials([usernamePassword(credentialsId: env.VPS_CREDENTIAL_ID,
                        usernameVariable: 'VPS_USER_USR', passwordVariable: 'VPS_USER_PSW')]) {
                        def remote = [name: 'remote-vm', host: env.VPS_IP,
                                      user: env.VPS_USER_USR, password: env.VPS_USER_PSW,
                                      allowAnyHosts: true]
                        def remoteDir = null
                        def localDir = null
                        try {
                            remoteDir = sshCommand(remote: remote,
                                command: 'umask 077; mktemp -d /tmp/jenkins-payment-service.XXXXXXXX').trim()
                            if (!(remoteDir ==~ /\/tmp\/jenkins-payment-service\.[A-Za-z0-9]{8}/)) {
                                error('Invalid remote deployment directory')
                            }
                            dir(pwd(tmp: true)) {
                                localDir = sh(script: 'set +x; umask 077; mktemp -d "$PWD/vault.XXXXXXXX"',
                                              returnStdout: true).trim()
                            }
                            withEnv(["DEPLOY_INPUT_DIR=${localDir}"]) {
                                withCredentials([string(credentialsId: env.VAULT_SECRET_CREDENTIAL_ID,
                                                        variable: 'VAULT_SECRET_ID')]) {
                                    // Shell expansion only: no secret in Groovy/SSH command strings.
                                    sh '''
                                        set +x
                                        set -eu
                                        umask 077
                                        printf '%s' "$VAULT_ROLE_ID" > "$DEPLOY_INPUT_DIR/vault-role-id"
                                        printf '%s' "$VAULT_SECRET_ID" > "$DEPLOY_INPUT_DIR/vault-secret-id"
                                        printf '%s' "$USER_CREDENTIALS_USR" > "$DEPLOY_INPUT_DIR/registry-user"
                                        printf '%s' "$USER_CREDENTIALS_PSW" > "$DEPLOY_INPUT_DIR/registry-password"
                                    '''
                                }
                                for (def name in ['vault-role-id', 'vault-secret-id', 'registry-user', 'registry-password']) {
                                    sshPut(remote: remote, from: "${localDir}/${name}", into: "${remoteDir}/")
                                }
                            }
                            sshPut(remote: remote, from: 'ci/deploy-vault.sh', into: "${remoteDir}/")
                            sshCommand(remote: remote, command: "bash '${remoteDir}/deploy-vault.sh' '${env.PAYMENT_PROFILE}'")
                        } finally {
                            // Also clean up transfer failures, before the remote script's trap is installed.
                            try {
                                if (remoteDir != null && remoteDir ==~ /\/tmp\/jenkins-payment-service\.[A-Za-z0-9]{8}/) {
                                    sshCommand(remote: remote, failOnError: false,
                                        command: "rm -f -- '${remoteDir}/vault-role-id' '${remoteDir}/vault-secret-id' '${remoteDir}/registry-user' '${remoteDir}/registry-password' '${remoteDir}/config.json' '${remoteDir}/deploy-vault.sh'; rmdir -- '${remoteDir}' 2>/dev/null || true")
                                }
                            } finally {
                                if (localDir != null) {
                                    withEnv(["DEPLOY_INPUT_DIR=${localDir}"]) {
                                        sh '''
                                            set +x
                                            rm -f -- "$DEPLOY_INPUT_DIR/vault-role-id" "$DEPLOY_INPUT_DIR/vault-secret-id" "$DEPLOY_INPUT_DIR/registry-user" "$DEPLOY_INPUT_DIR/registry-password"
                                            rmdir -- "$DEPLOY_INPUT_DIR"
                                        '''
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
