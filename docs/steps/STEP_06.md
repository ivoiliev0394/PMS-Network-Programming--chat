# Step 6 — Independent accounts and devices

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_05.md) · [Next](STEP_07.md)

## Two kinds of concurrency

| Feature | Scope | Limit |
|---|---|---|
| Multiple accounts | Different usernames in a single desktop window | Up to 20 local accounts |
| Multiple devices | Concurrent sessions for the same username | Up to four when the server starts with `PMS_MULTI_DEVICE=true` |

`AccountManager` owns the dynamic account list. Every `AccountContext` has its own `ChatService`, connection, status, conversations, history and unread counts. Changing selection leaves other sessions running. [Step 7](STEP_07.md) added the offline conversation workflow.

## Check isolation

1. Use **Register** or **Login** to add three accounts. Switch between them and send messages.
2. Choose **Logout** on one account. Check that the other two remain online and their history stays separate.
3. Log in again. **Forget account** removes the remembered local name. The PostgreSQL account remains available.
4. Restart the client. Names may be remembered. Passwords are never stored as preferences.
5. On an opt-in multi-device test server, sign in from a second device using the same account. Log out of one session and verify the other remains active.

## Evidence

Revision `0f31d50` recorded a successful `MultiAccountDemo` for three active accounts, session independence and logout. Manual checks included switching, communication, signing in again and forgetting a name. The later [multi-device extension](STEP_11_NEP_LOCAL_COMPLETION.md) has a separate test scope.
