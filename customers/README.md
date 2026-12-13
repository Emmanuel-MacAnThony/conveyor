# customers

Fake outside companies used to test Conveyor. Not part of the platform; each builds its own image.

- `acme/`: `payments` function that charges cards through fakepay
- `bolt/`: `emails` function, duplicates are harmless
- `demo/`: `sleep`, `hash`, `fetch` functions for load and limit tests (one written in a non-Java language)
- `fakepay/`: fake payment provider that counts charges per idempotency key
