# Aid post recovery

Retry a create with the same account, Idempotency-Key and original body. The API commits the command hash before contacting the PDS. A keyed create cannot replace an existing record. After an ambiguous failure the API reads that exact URI and accepts only matching content. A conflict requires reviewing the source before another submission.

The API checks account activation again when committing the workflow, receipt and response together. Deactivation cannot recall a public write already in flight. Incomplete intents expire under command retention and contain no session token or post body. Recovery requires an authenticated retry.
