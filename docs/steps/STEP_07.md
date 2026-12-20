# Step 7 — Contacts, groups and privacy

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_06.md) · [Next](STEP_08.md)

## Exercise the access rules

In **Find people**, invite another account. Accept from **Contacts**, open a private chat, create a group and add the contact. V12 added separate preferences for incoming calls and group additions. `ConversationRepository` checks permissions inside transactions.

**Contacts** supports accepting, declining and cancelling requests, removing contacts, blocking and unblocking. Categories can be created, renamed and deleted, with contacts moved between them. **My profile** manages profile data, visibility and **Clear profile data**.

| Profile visibility | Who can see protected fields | Private messaging |
|---|---|---|
| Everyone | Unblocked users | Mutually accepted contacts |
| Contacts | Accepted contacts in both directions | Mutually accepted contacts |
| Only me / `NOBODY` | Profile owner | Accepted contacts can still write |

A block in either direction takes priority. Public visibility alone grants no permission to start a private chat. A shared group has separate membership rules. Owners, admins and members have different rights to add or remove participants. The owner can confirm group deletion. **Make owner** and last-owner protection were added during stabilisation. Revoking membership cannot retract information someone has already seen.

## History and deletion

- V4 added `request_hash`. V5 introduced `message_hidden` and `chat_settings.cleared_through_id`.
- **Delete for me** hides one item. **Delete conversation for me** hides an old private history up to a cutoff. A new message brings the chat back without revealing the cleared history.
- **Delete for everyone** soft-deletes the sender's own message. Quoted and forwarded copies can survive. Full account deletion is a different operation.
- Offline recipients recover stored messages from history. Profile and group photo dialogs are independent. Changing a group avatar refreshes it for participants.

## Original acceptance

Revision `dbd6662` reported V1–V5, 126 assertions in `UpgradeDemo` and 16/16 manual checks. The public-chat scenario predates the mutual-contact correction.

| Checks | Scenario |
|---|---|
| 01–04 | Test accounts, profile, early public chat and offline delivery |
| 05–07 | Contacts-only visibility, acceptance and Only me |
| 08 | Categories |
| 09–11 | Hide for me, delete for everyone and clear private history |
| 12–13 | Groups, roles, removal, leaving and deletion |
| 14–15 | Block, unblock, invitations and contacts |
| 16 | Restart and PostgreSQL persistence |

[Database](../DATABASE.md) · [Protocol](../PROTOCOL.md) · [Later acceptance](../FINAL_ACCEPTANCE_1_10.md)
