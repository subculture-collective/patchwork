# Giving release checks

## Before enabling tier changes

Use the general fund's default Stripe portal. Keep connected organizations on
their own accounts. Match each active USD monthly price to the recipient and
tier version in `supporter_tier_prices`. A matching amount alone is insufficient.
Use one product per tier. In the portal allow price changes only, keep the
billing date unchanged and disable prorations. A switch changes the displayed
tier immediately and the new monthly amount applies at the next renewal.
Keep cancellation at period end, payment method updates and invoice history.

Deploy the subscription synchronization change before enabling switching.
When a subscription event arrives, the worker retrieves the current subscription.
Only a complete single-item subscription with a known price for that recipient
can replace the stored tier. On rollback disable switching first. Keep the
mappings for existing subscriptions and reconcile any changes made during rollout.

## Verification on 2026-12-17

The live USD catalog was checked against the general fund mappings for
Neighbor ($5), Block ($15) and Patch ($40). The platform and Connect endpoints
matched the 15 and 17 expected event types. No live payment was created.
The [incident runbook](incident-response.md) covers pending events and
cancellations. Queue metrics are a point-in-time check. Verify a notification
reaches an operator before relying on alerts.

The sandbox exercised one-time Checkout creation and same-key replay, monthly
Checkout creation, a portal session and a subscription update flow. Separate
API calls changed a test subscription from $5 to $15 to $40 and canceled it.
A connected sandbox account accepted a direct test payment without a platform
fee and refunded it. These checks did not submit the hosted Checkout form
or deliver a live webhook.

## Owner review

- Confirm the public business details, card statement descriptor and shortened
  descriptor identify Patchwork. Use a monitored support contact.
- Check successful payment and refund emails in Stripe. Confirm the first
  legitimate donor receives a receipt and can reach support.
- Verify account requirements and the permitted fundraising model with Stripe.
  Keep the general fund marked non-deductible unless its legal status changes.
- For the first genuine gift, reconcile the Stripe event, local payment state,
  receipt and eventual bank payout. Repeat for the first independently onboarded
  organization. Keep donor information and credentials out of issue reports.
