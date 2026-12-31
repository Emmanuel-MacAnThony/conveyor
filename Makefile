# Two loops, both local:
#   inner (many times an hour):  make test
#   outer (a few times a day):   make deploy
# Needs JDK 25+ on JAVA_HOME, Docker, kind and kubectl.

CLUSTER := conveyor
# A fixed tag, never :latest. With :latest Kubernetes always tries to pull from a registry,
# and the pod fails with ErrImagePull because kind only has the image locally.
TAG     := dev
IMAGES  := conveyor/agent:$(TAG) conveyor/platform:$(TAG) demo/hash:$(TAG)
MVN     := ./mvnw -B

.PHONY: test build images image-check agent-image-check cluster load deploy e2e clean

## Inner loop: compile and test everything. No Docker images, no Kubernetes.
test:
	$(MVN) test

## All jars, tests skipped (run `make test` for those).
build:
	$(MVN) package -DskipTests

## Images are built from the repo root because each needs the root pom.
images:
	docker build -f agent/Dockerfile    -t conveyor/agent:$(TAG)    .
	docker build -f platform/Dockerfile -t conveyor/platform:$(TAG) .
	docker build -f customers/demo/hash/Dockerfile -t demo/hash:$(TAG) customers/demo

## Tests for the platform image: builds it, runs it, checks it from outside.
image-check:
	./scripts/check-image.sh

## Tests for the agent image: runs it beside the demo handler, as in a runner pod.
agent-image-check:
	./scripts/check-agent-image.sh

## Create the local cluster once (1 control plane + 3 workers).
cluster:
	kind create cluster --config kind-config.yaml

## kind nodes can't see your local Docker images; this copies them in.
load:
	kind load docker-image $(IMAGES) --name $(CLUSTER)

## Outer loop: fresh images into the cluster, then apply the manifests.
deploy: images load
	kubectl apply -k deploy/

## End-to-end tests against the running cluster.
e2e:
	$(MVN) -f e2e/pom.xml verify

## Delete the cluster and all build output.
clean:
	-kind delete cluster --name $(CLUSTER)
	$(MVN) clean
