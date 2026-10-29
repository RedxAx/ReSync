package restudio.resync.server;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import restudio.resync.core.ConnectionInfo;
import restudio.resync.core.Session;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Objects;

final class ProtocolQaActor implements InvocationHandler {
    private final ConnectionInfo connection;
    private final Session session;
    private final AuthorityEpoch epoch;
    private final long admittedEpoch;
    private final String clientId;

    private ProtocolQaActor(ConnectionInfo connection, Session session, AuthorityEpoch epoch, long admittedEpoch) {
        this.connection = connection;
        this.session = session;
        this.epoch = epoch;
        this.admittedEpoch = admittedEpoch;
        this.clientId = Objects.requireNonNull(ProtocolRequestAuthority.trustedClientId(connection, session));
    }

    static CommandSender create(ConnectionInfo connection, Session session, AuthorityEpoch epoch, long admittedEpoch) {
        ProtocolQaActor actor = new ProtocolQaActor(connection, session, epoch, admittedEpoch);
        if (!actor.current()) throw new SecurityException("QA client authority changed");
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(), new Class<?>[]{CommandSender.class}, actor);
    }

    static String identity(CommandSender sender) {
        if (!Proxy.isProxyClass(sender.getClass()) || !(Proxy.getInvocationHandler(sender) instanceof ProtocolQaActor actor)) return null;
        return actor.current() ? "resync.qa/client/" + actor.clientId : null;
    }

    private boolean current() {
        return Bukkit.isPrimaryThread() && connection.hasProtocolResourceAccess() && epoch.current() == admittedEpoch
            && clientId.equals(ProtocolRequestAuthority.trustedClientId(connection, session));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
        return switch (method.getName()) {
            case "getName" -> "ReStudio QA " + clientId;
            case "hasPermission", "isPermissionSet" -> current() && arguments != null && arguments.length == 1 && "resync.qa".equals(arguments[0]);
            case "isOp" -> false;
            case "setOp", "addAttachment", "removeAttachment", "recalculatePermissions" -> throw new UnsupportedOperationException("QA actor permissions are immutable");
            case "equals" -> proxy == arguments[0];
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> "ReStudio QA " + clientId;
            default -> {
                if (!current()) throw new SecurityException("QA client authority changed");
                try { yield method.invoke(Bukkit.getConsoleSender(), arguments); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            }
        };
    }
}
