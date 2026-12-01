pipeline {
    agent {
        kubernetes {
            yamlFile 'TodoListChartCICD/utils/K8SPod.yaml'
            defaultContainer 'shell'
        }
    }

    stages {
        stage('Setup') {
            steps {
                script {
                    def varsFile = 'TodoListChartCICD/utils/vars.yaml'
                    load("TodoListChartCICD/utils/setup.groovy").call(varsFile)
                    sh 'env'
                }
            }
        }

        stage('Checkout') {
            steps {
                dir('Todo-list') {
                    script {
                        checkout scmGit(branches: [[name: REF]], userRemoteConfigs: [[credentialsId: GITHUB_CREDENTIALS_ID, url: 'https://github.com/Netanel-Iyov/Todo-list']])
                        
                        // set the image tag to be the commit hash in case of testing env deployment
                        if (RELEASE_ENVIRONMENT == 'testing') {
                            container('git') {
                                sh "git config --global --add safe.directory ${pwd()}"
                                def tag = sh returnStdout: true, script: 'git rev-parse HEAD'
                                
                                env.IMAGE_TAG = tag.trim()
                            }
                        }
                    }
                }
            }
        }

        stage('Build') {
            parallel {
                stage("Build API & Push To Registry") {
                    steps {
                        dir("Todo-list/api") {
                            script {
                                container('docker') {
                                    withCredentials([usernamePassword(credentialsId: DOCKER_REGISTRY_CREDENTIALS, usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_PASS')]) {
                                        // Not docker.withRegistry: the k8s plugin double-quotes its args, so the shell expands the $ in robot$jenkins-ci.
                                        withEnv(["DOCKER_CONFIG=${pwd(tmp: true)}/docker-api"]) {
                                            try {
                                                sh 'mkdir -p "$DOCKER_CONFIG" && printf "%s" "$REGISTRY_PASS" | docker login -u "$REGISTRY_USER" --password-stdin "$DOCKER_REGISTRY"'
                                                def imageTag = "${API_IMAGE}:${IMAGE_TAG}"
                                                sh "docker build --no-cache -t ${imageTag} -f Dockerfile.prod ."
                                                sh "docker push ${imageTag}"

                                                env.API_TAG = imageTag
                                            } finally {
                                                sh 'rm -rf "$DOCKER_CONFIG"'
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            
                stage("Build Client & Push To Registry") {
                    steps {
                        dir("Todo-list/client") {
                            script {
                                container('docker') {
                                    withCredentials([usernamePassword(credentialsId: DOCKER_REGISTRY_CREDENTIALS, usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_PASS')]) {
                                        // Own config dir: this stage runs in parallel with the API build in the same container.
                                        withEnv(["DOCKER_CONFIG=${pwd(tmp: true)}/docker-client"]) {
                                            try {
                                                sh 'mkdir -p "$DOCKER_CONFIG" && printf "%s" "$REGISTRY_PASS" | docker login -u "$REGISTRY_USER" --password-stdin "$DOCKER_REGISTRY"'
                                                def imageTag = "${CLIENT_IMAGE}:${IMAGE_TAG}"
                                                sh "docker build --no-cache --build-arg REACT_APP_API_BASE=${REACT_APP_API_BASE} -t ${imageTag} -f Dockerfile.prod ."
                                                sh "docker push ${imageTag}"

                                                env.CLIENT_TAG = imageTag
                                            } finally {
                                                sh 'rm -rf "$DOCKER_CONFIG"'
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

        stage('Deploy') {
            stages {
                stage('Checkout Todo-List Chart Repository') {
                    steps {
                        container('git') {
                            dir('Todo-List-Chart') {
                                git credentialsId: GITHUB_CREDENTIALS_ID, url: 'https://github.com/Netanel-Iyov/ArgoCD-GitOps.git', branch: ARGOCD_GITOPS_BRANCH
                            }
                        }
                    }
                }

                stage('Update Application Values') {
                    steps {
                        dir('Todo-List-Chart') {
                            container('git') {
                                script {
                                    // Read the YAML file into a string
                                    def yamlContent = readFile(APPLICATION_MANIFEST)
                                    
                                    // Replace the image tags using the environment variables
                                    yamlContent = yamlContent.replaceAll(/${DOCKER_REPOSITORY}\/todo-list-client.*:.+/, CLIENT_TAG)
                                    yamlContent = yamlContent.replaceAll(/${DOCKER_REPOSITORY}\/todo-list-api.*:.+/, API_TAG)
                                    
                                    // Write the modified YAML content back to the file
                                    writeFile file: APPLICATION_MANIFEST, text: yamlContent
                                    
                                    echo "${APPLICATION_MANIFEST} file has been updated with new versions..."
                                    sh "cat ${APPLICATION_MANIFEST}"

                                    withCredentials([gitUsernamePassword(credentialsId: GITHUB_CREDENTIALS_ID)]) {
                                        sh """
                                            git config --global --add safe.directory ${pwd()}
                                            git config --global user.name "Jenkins-CI-CD-Pipeline"
                                            git config --global user.email "jenkins@jenkins.niyov.com"
                                            git add .

                                            git commit -m 'Jenkins CI-CD Pipeline: Updating ${APPLICATION_MANIFEST}, for ${REVISION}'
                                            git push --set-upstream origin ${ARGOCD_GITOPS_BRANCH}
                                        """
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