# Step 2 — JavaFX desktop interface

[Project](../../README.md) · [Index](../README.md) · [Previous](STEP_01.md) · [Next](STEP_03.md)

## Open a window

With the local server running, execute `mvn -pl chat-client-javafx javafx:run` from the project root. For a registered account use **Register** or **Login**, switch accounts and open a conversation. Check **History**, **Mention**, **Attach file**, **Record voice**, **Audio call** and **Video call** in the current client.

## From layout to actions

`Main` and `ChatApplication` start the desktop module. The main window separates accounts, conversations and the selected chat. [Step 3](STEP_03.md) connected this view to the network. Steps 5–8 added authentication, account and conversation management and message actions.

| File in the JavaFX module | Purpose |
|---|---|
| [main.fxml](../../chat-client-javafx/src/main/resources/labnet/fx/main.fxml) | Layout and action bindings |
| [style.css](../../chat-client-javafx/src/main/resources/labnet/fx/style.css) | Shared theme and visual states |
| [MainController](../../chat-client-javafx/src/main/java/labnet/fx/MainController.java) | Event handlers and view coordination |
| `ConversationActions`, `UiText`, `model/ChatLine` | Dialogs, text and message presentation |

The Step 8 interface used English labels, white incoming and green outgoing bubbles, time and status. Navigation exposed **Contacts**, **Groups**, **Find people**, **My profile** and **Refresh**. Quotes and forwarded material had distinct sections. The context menus followed the same theme.

## Verification

The local Step 8 build and visual check 01 covered the interface, dialogs and menus. FXML interprets a leading `@` as a resource reference. The button therefore uses **Mention**, while the resulting text contains `@username`.

[Architecture](../ARCHITECTURE.md) · [Message actions](STEP_08.md)
