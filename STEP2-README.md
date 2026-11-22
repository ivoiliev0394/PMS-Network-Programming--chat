# Step 2.1 - JavaFX UI starter

This is an **additive patch** for the Maven project created in Step 1.
It preserves all existing source files and the Git history. Extract these files
into the **existing project root** (the folder that contains `.git`, `pom.xml`,
`chat-common`, `chat-server`, `chat-client-console`, and `chat-tests`).
Allow replacing only the existing root `pom.xml`.

## Changes

- Adds `<module>chat-client-javafx</module>` to the root `pom.xml`.
- Adds `chat-client-javafx/pom.xml` using JavaFX Controls + FXML 21.0.10.
- Adds `Main.java`, `ChatApplication.java`, `MainController.java`.
- Adds `main.fxml` and `style.css`.

## Run in IntelliJ

1. Reload all Maven projects.
2. Run root Maven `clean`, then `test`: the original seven demos should still pass.
3. In the Maven window, expand `chat-client-javafx` and run `Plugins > javafx > javafx:run`,
   or in the IDE terminal from the project root use:

   `mvn -pl chat-client-javafx javafx:run`

4. You should see the JavaFX window. Select `ana`, `boris`, or `iva`, choose
   a recipient, write text, and click **Preview send**. The entry appears locally.

## Scope

This first substep is a **local interface preview**. It does **not** authenticate,
open network connections, or send real messages. The window clearly labels that
state. In Step 2.2 we will connect the UI to the working localhost server, with
network requests off the JavaFX Application Thread.

## Troubleshooting

- If Maven cannot resolve JavaFX dependencies, ensure Maven is online and reload.
- The project compiles for Java 21 (`maven.compiler.release=21`), although the
  developer may currently use Java 27 to run it.
- Do not run `ChatApplication` directly with an ordinary classpath configuration;
  use `javafx:run` to let the plugin set up JavaFX native dependencies.
- The current server and its `.local/` TLS files remain untouched.

## Git

After verifying the window, run `git status`. You should see a new module,
modified root `pom.xml`, and this documentation. Review, commit, and push.
