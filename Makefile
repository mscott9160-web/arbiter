.PHONY: classifier-train eval-classifier eval-dry-run smoke gateway-test gateway-pgvector classifier-test cache-eval dev up down

smoke:
	python scripts/smoke.py

gateway-test:
	$${MAVEN_CMD:-mvn} -f gateway/pom.xml test -B

gateway-pgvector:
	$${MAVEN_CMD:-mvn} -f gateway/pom.xml spring-boot:run "-Dspring-boot.run.profiles=pgvector"

classifier-test:
	python -m pytest -q classifier-svc/tests

cache-eval:
	python eval/cache_poisoning.py

# Dependencies only, ports on localhost, dev-only credentials.
dev:
	ARBITER_API_KEYS=$${ARBITER_API_KEYS:-dev:dev-only-key-never-use-in-production} \
	ARBITER_POSTGRES_PASSWORD=$${ARBITER_POSTGRES_PASSWORD:-arbiter_dev_only} \
	docker compose -f compose.yaml -f compose.dev.yaml up -d --build postgres redis classifier
	@echo "Dependencies are running. Start the gateway with 'make gateway-pgvector'."

# Full self-hosted stack from .env (see README Quickstart).
up:
	docker compose up -d --build

down:
	docker compose down

eval-classifier:
	python eval/routing/run_eval.py --classifier-only

eval-dry-run:
	python eval/routing/run_eval.py --dry-run --out /tmp/arbiter-eval

classifier-train:
	python -m pip install -q -r classifier-svc/training/requirements.txt
	python classifier-svc/training/train.py
