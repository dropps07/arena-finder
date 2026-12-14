# Hosting Arena Finder live for free

Checked 15 December 2026. Free tiers change often — re-check the
linked pages before relying on a number.

## The stack that has to fit

6 Spring Boot services (auth, arena, booking, notification, AI,
gateway) + nginx frontend + 3 Postgres + Kafka + Redis. That shape
decides the answer: PaaS free tiers give you one small sleeping
service, which cannot hold this. A free VM running the existing
`docker-compose.yml` can.

## Recommendation: Oracle Cloud Always Free VM (₹0)

One Ampere A1 VM running the whole compose stack behind Caddy
(`docker-compose.prod.yml` + `Caddyfile` in this repo).

- Always Free A1 is now **2 OCPUs + 12 GB RAM total** (halved from
  4/24 in June 2026), 200 GB block storage, 10 TB outbound/month,
  home region only, card required at sign-up, capacity often
  unavailable in busy regions, and Oracle may reclaim instances
  idle under 20% CPU/network/memory for 7 days.
  Sources: https://leanopstech.com/blog/oracle-cloud-always-free-limits/
  and https://fastero.com/blog/free-database-hosting (Oracle section,
  read 3 Dec 2026).
- 12 GB fits this stack with the prod override's JVM caps
  (`-Xmx384m` per service, Kafka 512 MB, Redis 128 MB): roughly
  6×0.6 GB JVMs + 3×0.3 GB Postgres + Kafka/Redis/OS ≈ 6–7 GB.
- ARM note: all images used here (postgres, redis, nginx, caddy,
  Temurin-based service Dockerfiles) publish arm64 builds;
  `confluentinc/cp-kafka:7.6.0` is multi-arch. If a build fails on
  ARM, that service is the one to check first.
- ₹0 conditions: stay within 2 OCPU/12 GB, home region, Always
  Free shapes only, delete the 30-day trial resources, set a
  billing alert anyway. A domain is the only optional cost
  (~₹800/yr); a free subdomain (e.g. DuckDNS) works with Caddy.

### Step by step

1. Oracle Cloud sign-up (card for verification), pick a home
   region with A1 capacity (Mumbai/Hyderabad for India latency;
   retry at odd hours if "out of capacity").
2. Create VM: Ubuntu 24.04, `VM.Standard.A1.Flex`, 2 OCPU, 12 GB,
   100 GB boot volume. Open ingress 80/443 in the VCN security
   list; SSH (22) from your IP only.
3. On the VM: install Docker + compose plugin, `ufw allow 80,443`,
   clone the repo.
4. Create `.env` on the VM (never commit it): strong `JWT_SECRET`,
   DB passwords, `RAZORPAY_KEY_ID/SECRET` (test mode),
   `RAZORPAY_WEBHOOK_SECRET`, `GROQ_API_KEY` if used,
   `DOMAIN=your.domain`, `CORS_ALLOWED_ORIGINS=https://your.domain`,
   `AUTH_COOKIE_SECURE=true`.
5. Point DNS A record at the VM public IP, then:
   `docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build`
   Caddy fetches a Let's Encrypt certificate automatically.
   Only Caddy publishes ports; DB/Kafka/Redis/services stay
   internal (prod override removes their host ports, kafka-ui is
   profile-gated off).
6. Razorpay webhook: dashboard → Webhooks → URL
   `https://your.domain/bookings/payments/webhook`, secret =
   `RAZORPAY_WEBHOOK_SECRET`. Synchronous verify already works
   without it; the webhook is reconciliation.
7. Seed/demo: arena seeds load on first arena-service start;
   demo logins `player@arena.com` / `owner@arena.com`
   (`password123`) — change or disable them before sharing the
   link publicly, they are in the repo.
8. Backups: nightly `pg_dump` of the three DBs to Oracle Object
   Storage (20 GB Always Free) or pull dumps to your Mac with
   cron + scp. Test a restore once.
9. Updates: `git pull && docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build`.
   Watch `docker stats` the first day; if RAM is tight, drop
   notification-service (Kafka consumer only logs) or lower
   `-Xmx` in the prod override.

Risks, honestly: A1 capacity may take days of retries; idle
reclamation if nobody uses it (real demo traffic + the services'
own healthchecks usually keep memory above the line — do not
fake load to dodge it); Oracle can change Always Free again;
you are the sysadmin (patch Ubuntu monthly).

## Alternative: Render + Neon + Upstash + Aiven (also ₹0, worse fit)

- Render free web services: 0.1 CPU/512 MB, sleep after 15 min
  idle, ~1 min wake, 750 instance-hours/workspace/month — one
  service awake all month, not six. Free Postgres 1 GB expires
  30 days after creation (+14-day grace, then deleted).
  Sources: https://render.com/articles/platforms-with-a-real-free-tier-for-developers-in-2026
  and https://socketjournal.com/render-free-tier-deploy/
  (checked 10 Dec 2026).
- Neon free Postgres: 1 GB/project, 100 CU-hours/project/month,
  scales to zero after 5 min, no expiry — could host all three
  DBs as three projects. Upstash Redis free: 250 MB, 500K
  commands/month, 1 database.
  Source: https://fastero.com/blog/free-database-hosting
  (checked 2 Dec 2026).
- Kafka is the blocker: Upstash Kafka was discontinued
  11 March 2025. Aiven has a genuine free Kafka (250 KiB/s,
  5 topics, 3-day retention, may power off when idle);
  Redpanda Serverless is pay-as-you-go with $100/30-day trial
  credit, not a free tier.
  Sources: https://webcodingcenter.com/apache-kafka/aiven-redpanda-and-other-independent-kafka-platforms--free-tiers-compared-which-need-no-credit-card.html
  and http://toolradar.com/guides/managed-kafka-pricing-compared
- Verdict: possible only by collapsing services or accepting
  sleep/wake on every hop (gateway → service → DB each cold).
  Fine for a screenshot demo, bad for a recruiter clicking
  through booking + payment. Keep as fallback if Oracle
  capacity never lands; then deploy gateway+frontend on Render,
  DBs on Neon, Redis on Upstash, Kafka on Aiven, and say
  "first load takes a minute" on the landing page.

## Railway / Fly.io / Koyeb (not free for this)

- Railway: $5 one-time trial, then Free plan $5 usage/month,
  max 3 services at 0.5 GB, sleeps — cannot hold 6 services +
  Kafka. Fly.io: new Free plan Nov 2026 is $1/7 days without a
  card, then $5 usage/month with a card, max 3 Machines; above
  that it bills pay-as-you-go. Koyeb: free Starter closed to
  new sign-ups Feb 2026; new accounts start at Pro $29/month.
  Sources: https://snapdeploy.dev/state-of-free-hosting
  (verified Sep–Dec 2026) and
  https://gregale.dev/articles/free-backend-hosting-tiers-compared
  (checked 28 Nov–4 Dec 2026).

## What "free" still costs

Your time (setup + patching), a card on file at Oracle, and
demo-grade reliability: one VM, no HA, cold builds on deploy.
For an intern-application demo link that is the right trade.
