package labnet.fx;

import labnet.client.ChatService;
import labnet.client.ChatService.State;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static java.util.Map.entry;

/** Bulgarian texts for states, server error codes and client-side failures. */
public final class UiText {
    private static final Map<String, String> CODES = Map.ofEntries(
            entry("AUTH_FAILED", "Грешен демо токен"),
            entry("AUTH_REQUIRED", "Изисква се удостоверяване"),
            entry("AUTH_PENDING", "Удостоверяването още не е приключило"),
            entry("ALREADY_AUTHENTICATED", "Връзката вече е удостоверена"),
            entry("NOT_LOGGED_IN", "Не сте влезли"),
            entry("ALREADY_LOGGED_IN", "Вече сте влезли"),
            entry("NAME_IN_USE", "Акаунтът вече е влязъл през друга връзка"),
            entry("FORBIDDEN", "Името не съвпада с удостоверения акаунт"),
            entry("NO_SUCH_USER", "Потребителят не е на линия"),
            entry("SLOW_RECIPIENT", "Получателят не смогва да чете (бавен клиент)"),
            entry("BAD_PAYLOAD", "Невалидно съобщение"),
            entry("BAD_TYPE", "Непозната команда"),
            entry("BUSY", "Сървърът е претоварен — опитайте отново"),
            entry("IN_FLIGHT", "Има неприключени заявки"),
            entry("SESSION_CLOSED", "Сесията е затворена"),
            entry("EXPIRED", "Заявката чака твърде дълго и не беше изпълнена"),
            entry("FAILED", "Грешка на сървъра при обработката"));

    private UiText() {}

    public static Path keyDirectory() { return Path.of(".local", "tls").toAbsolutePath(); }

    public static String state(State state) {
        return switch (state) {
            case DISCONNECTED -> "Не е свързан";
            case CONNECTING -> "Свързване…";
            case ONLINE -> "На линия";
            case FAILED -> "Грешка";
        };
    }

    public static String state(State state, Throwable cause) {
        return cause == null ? state(state) : state(state) + ": " + describe(cause);
    }

    public static String describe(Throwable error) {
        Throwable e = error;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null)
            e = e.getCause();
        if (e instanceof ChatService.ServerError server)
            return CODES.getOrDefault(server.code(), "Грешка от сървъра: " + server.code());
        if (e instanceof ChatService.UnknownOutcome) return "Няма потвърждение — резултатът е неизвестен";
        if (e instanceof ChatService.LocalReject local) return local.getMessage();
        if (e instanceof ChatService.ConnectionLost) return "Връзката е прекъсната";
        if (e instanceof ConnectException) return "Сървърът не е достъпен";
        if (e instanceof SocketTimeoutException) return "Времето за свързване изтече";
        if (e instanceof SSLException) return "TLS проверката е неуспешна (сертификат или име на сървъра)";
        if (e instanceof NoSuchFileException)
            return "Липсват TLS ключовете в " + keyDirectory() + " — стартирайте първо ChatServer от корена на проекта";
        if (e instanceof TimeoutException) return "Сървърът не отговори навреме";
        if (e instanceof EOFException) return "Връзката е затворена";
        String message = e.getMessage();
        if (message != null && message.startsWith("No demo credential"))
            return "Няма демо токен за този акаунт (създайте го с /user в конзолата на сървъра)";
        return message == null ? e.getClass().getSimpleName() : message;
    }

    /** {@code delivered=3;failed=0} → „Доставено до 3, неуспешни: 0“. */
    public static String delivery(String receipt) {
        var matcher = java.util.regex.Pattern.compile("delivered=(\\d+);failed=(\\d+)").matcher(receipt);
        return matcher.matches()
                ? "Доставено до " + matcher.group(1) + ", неуспешни: " + matcher.group(2)
                : receipt;
    }
}
