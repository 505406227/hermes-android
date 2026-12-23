/*
 * Kotlin syntax front-end for ui_inventory.py. Each packet contains one
 * LF-normalised UTF-8 source file. Output spans are Unicode code points,
 * not UTF-16 offsets, so Python can slice text containing emoji safely.
 */
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.*;

class UiPsi {
    private final StringBuilder json = new StringBuilder("[");
    private final int[] position;
    private final Map<String, Integer> callbacks = new HashMap<>();

    private UiPsi(String contents) {
        position = new int[contents.length() + 1];
        int n = 0;
        for (int i = 0; i < contents.length(); i++) {
            position[i] = n;
            if (!Character.isLowSurrogate(contents.charAt(i))) n++;
        }
        position[contents.length()] = n;
    }

    private int start(PsiElement item) {
        return item == null ? -1 : position[item.getTextRange().getStartOffset()];
    }
    private int end(PsiElement item) {
        return item == null ? -1 : position[item.getTextRange().getEndOffset()];
    }
    private static String text(PsiElement item) {
        return item == null ? "" : item.getText();
    }

    private void append(Object value) {
        if (value == null) json.append("null");
        else if (value instanceof Number || value instanceof Boolean) json.append(value);
        else if (value instanceof Collection<?> list) {
            json.append('[');
            boolean first = true;
            for (Object x : list) {
                if (!first) json.append(',');
                first = false;
                append(x);
            }
            json.append(']');
        } else {
            json.append('"');
            String str = value.toString();
            for (int i = 0; i < str.length(); i++) {
                char c = str.charAt(i);
                if (c == '\\' || c == '"') json.append('\\').append(c);
                else if (c < 32) json.append("\\u00").append(Character.forDigit(c / 16, 16)).append(Character.forDigit(c % 16, 16));
                else json.append(c);
            }
            json.append('"');
        }
    }

    private void emit(String type, PsiElement item, Object... details) {
        if (json.length() != 1) json.append(',');
        json.append("[\"").append(type).append("\",").append(start(item)).append(',').append(end(item));
        for (Object detail : details) {
            json.append(',');
            append(detail);
        }
        json.append(']');
    }

    private List<List<Object>> params(List<KtParameter> params) {
        List<List<Object>> result = new ArrayList<>(params.size());
        for (var p : params) {
            result.add(Arrays.asList(p.getName(), text(p.getTypeReference()), start(p.getDefaultValue()), end(p.getDefaultValue()), p.isVarArg()));
        }
        return result;
    }

    private void record(PsiElement e) {
        if (e instanceof PsiErrorElement err) {
            emit("!", e, err.getErrorDescription());
        } else if (e instanceof KtImportDirective imp) {
            var path = imp.getImportedFqName();
            emit("U", e, path == null ? "" : path.asString(), imp.getAliasName(), imp.isAllUnder());
        } else if (e instanceof KtEnumEntry entry) {
            var args = new ArrayList<List<Object>>();
            for (var sup : entry.getSuperTypeListEntries()) {
                if (sup instanceof KtSuperTypeCallEntry sc) {
                    for (var a : sc.getValueArguments()) {
                        var x = a.getArgumentExpression();
                        var key = a.getArgumentName();
                        args.add(Arrays.asList(key == null ? "" : key.getAsName().asString(), start(x), end(x), false));
                    }
                }
            }
            emit("E", e, entry.getName(), args);
        } else if (e instanceof KtClassOrObject obj) {
            var supers = obj.getSuperTypeListEntries().stream().map(x -> text(x.getTypeReference())).toList();
            emit("T", e, obj.getName(), obj.hasModifier(KtTokens.PRIVATE_KEYWORD), params(obj.getPrimaryConstructorParameters()), supers,
                obj instanceof KtObjectDeclaration ? "object" : obj.hasModifier(KtTokens.ENUM_KEYWORD) ? "enum" : "class");
        } else if (e instanceof KtNamedFunction fn) {
            var annotations = fn.getAnnotationEntries().stream().map(x -> String.valueOf(x.getShortName())).toList();
            emit("F", e, fn.getName(), fn.hasModifier(KtTokens.PRIVATE_KEYWORD), params(fn.getValueParameters()), annotations,
                text(fn.getReceiverTypeReference()), text(fn.getTypeReference()), fn.hasModifier(KtTokens.OVERRIDE_KEYWORD));
        } else if (e instanceof KtProperty prop) {
            var init = prop.getDelegateExpressionOrInitializer();
            emit("D", e, prop.getName(), text(prop.getTypeReference()), start(init), end(init), prop.isLocal());
        } else if (e instanceof KtCallExpression call) {
            var args = new ArrayList<List<Object>>();
            for (var a : call.getValueArguments()) {
                var x = a.getArgumentExpression();
                args.add(Arrays.asList(text(a.getArgumentName()), start(x), end(x), a instanceof KtLambdaArgument));
            }
            var receiver = e.getParent() instanceof KtQualifiedExpression q && q.getSelectorExpression() == e ? q.getReceiverExpression() : null;
            emit("C", e, text(call.getCalleeExpression()), start(receiver), end(receiver), args);
        } else if (e instanceof KtCallableReferenceExpression ref) {
            emit("R", e, ref.getCallableReference().getReferencedName(), text(ref.getReceiverExpression()));
        } else if (e instanceof KtWhenEntry arm) {
            var subject = arm.getParent() instanceof KtWhenExpression w ? w.getSubjectExpression() : null;
            emit("W", e, text(subject), Arrays.stream(arm.getConditions()).map(KtWhenCondition::getText).toList(), start(arm.getExpression()));
        } else if (e instanceof KtIfExpression expr) {
            emit("I", e, start(expr.getCondition()), end(expr.getCondition()), start(expr.getThen()), start(expr.getElse()));
        } else if (e instanceof KtForExpression loop) {
            emit("L", e, text(loop.getLoopParameter()), text(loop.getLoopRange()),
                start(loop.getLoopRange()), end(loop.getLoopRange()));
        } else if (e instanceof KtStringTemplateExpression) {
            emit("Q", e, "");
        } else if (e instanceof KtBlockExpression) {
            emit("X", e, "");
        } else if (e instanceof KtNameReferenceExpression ref &&
                   !(ref.getParent() instanceof KtValueArgumentName) &&
                   callbacks.containsKey(ref.getReferencedName())) {
            emit("A", e, ref.getReferencedName());
        } else if (e instanceof KtUnaryExpression x &&
                   (x.getOperationToken() == KtTokens.PLUSPLUS || x.getOperationToken() == KtTokens.MINUSMINUS)) {
            emit("M", e, text(x.getBaseExpression()), x.getOperationReference().getText(), -1, -1);
        } else if (e instanceof KtLambdaExpression lambda) {
            emit("B", e, lambda.getValueParameters().stream().map(KtParameter::getText).toList());
        } else if (e instanceof KtBinaryExpression bin && KtTokens.ALL_ASSIGNMENTS.contains(bin.getOperationToken())) {
            emit("S", e, text(bin.getLeft()), bin.getOperationReference().getText(), start(bin.getRight()), end(bin.getRight()));
        } else if (e instanceof KtBinaryExpression bin && bin.getOperationReference().getText().equals("to")) {
            emit("P", e, text(bin.getLeft()), start(bin.getRight()), end(bin.getRight()));
        }
    }

    private void walk(PsiElement root) {
        List<KtParameter> parameters = root instanceof KtNamedFunction fn ? fn.getValueParameters() :
            root instanceof KtClassOrObject obj ? obj.getPrimaryConstructorParameters() : List.of();
        for (var param : parameters) {
            var typ = text(param.getTypeReference());
            if (typ.contains("->") || typ.contains("Function")) callbacks.merge(param.getName(), 1, Integer::sum);
        }
        record(root);
        for (PsiElement child = root.getFirstChild(); child != null; child = child.getNextSibling()) walk(child);
        for (var param : parameters) {
            var typ = text(param.getTypeReference());
            if (typ.contains("->") || typ.contains("Function")) {
                callbacks.computeIfPresent(param.getName(), (k, count) -> count == 1 ? null : count - 1);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var disposable = Disposer.newDisposable();
        var input = new DataInputStream(new BufferedInputStream(System.in));
        var out = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        try {
            var config = new CompilerConfiguration();
            org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt.setExtensionsStorage(config,
                    new org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar.ExtensionStorage());
            var env = KotlinCoreEnvironment.createForProduction(disposable, config, EnvironmentConfigFiles.JVM_CONFIG_FILES);
            var factory = new KtPsiFactory(env.getProject(), false);
            while (true) {
                int length = input.readInt();
                if (length == -1) break;
                byte[] data = new byte[length];
                input.readFully(data);
                String source = new String(data, StandardCharsets.UTF_8);
                var file = factory.createFile("Input.kt", source);
                var parser = new UiPsi(source);
                parser.emit("K", file, file.getPackageFqName().asString());
                parser.walk(file);
                out.println(parser.json.append(']'));
                if (out.checkError()) throw new IOException("Kotlin syntax receiver closed");
            }
        } finally {
            Disposer.dispose(disposable);
        }
    }
}
