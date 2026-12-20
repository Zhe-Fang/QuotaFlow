.PHONY: infra up up-observability down test verify e2e demo frontend-check

COMPOSE_INFRA := docker compose -f docker/docker-compose.yml
COMPOSE_FULL  := $(COMPOSE_INFRA) -f docker/docker-compose.full.yml
COMPOSE_OBS   := $(COMPOSE_FULL) -f docker/docker-compose.observability.yml

infra:
	$(COMPOSE_INFRA) up -d

up:
	$(COMPOSE_FULL) up --build -d

up-observability:
	$(COMPOSE_OBS) up --build -d

down:
	$(COMPOSE_OBS) down

frontend-check:
	cd frontend && npm run lint && npm test && npm run build

test:
	./mvnw test -B

verify:
	./mvnw clean verify -Pintegration-tests -B

e2e:
	bash ./scripts/verify-e2e.sh

demo:
	python3 ./examples/openai_client_demo.py
