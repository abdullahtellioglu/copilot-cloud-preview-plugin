package com.example.copilot.cloud;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Element;

/** Removes development-only dependencies from archive copies, never the working tree. */
final class BuildFileFilter {
    private static final Set<String> OPTIONAL_CONFIGURATIONS = Set.of("optional", "developmentOnly");

    static boolean appliesTo(String filename) {
        return Set.of("pom.xml", "build.gradle", "build.gradle.kts").contains(filename);
    }

    static byte[] filter(String filename, byte[] content) throws IOException {
        return filename.equals("pom.xml") ? maven(content) : gradle(content);
    }

    private static byte[] maven(byte[] content) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override
                public void fatalError(org.xml.sax.SAXParseException error) throws org.xml.sax.SAXException { throw error; }
            });
            var document = builder.parse(new ByteArrayInputStream(content));
            var dependencies = document.getElementsByTagNameNS("*", "dependency");
            boolean changed = false;
            for (int i = dependencies.getLength() - 1; i >= 0; i--) {
                var dependency = dependencies.item(i);
                for (var child = dependency.getFirstChild(); child != null; child = child.getNextSibling()) {
                    if (child instanceof Element element && "optional".equals(element.getLocalName())
                            && "true".equalsIgnoreCase(element.getTextContent().trim())) {
                        dependency.getParentNode().removeChild(dependency);
                        changed = true;
                        break;
                    }
                }
            }
            if (!changed) return content;
            var transformers = TransformerFactory.newInstance();
            transformers.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            transformers.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            transformers.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            var transformer = transformers.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            var output = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(document), new StreamResult(output));
            return output.toByteArray();
        } catch (Exception e) {
            throw new IOException("Cannot prepare pom.xml for upload: " + e.getMessage(), e);
        }
    }

    private static byte[] gradle(byte[] content) throws IOException {
        String source = new String(content, StandardCharsets.UTF_8);
        List<Token> tokens = tokenize(source);
        List<int[]> removed = new ArrayList<>();
        var blocks = new ArrayDeque<Boolean>();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            boolean inDependencies = !blocks.isEmpty() && blocks.peek();
            if (!token.quoted && token.text.equals("{")) {
                blocks.push(inDependencies || (i > 0 && tokens.get(i - 1).text.equals("dependencies")));
            } else if (!token.quoted && token.text.equals("}")) {
                if (blocks.isEmpty()) throw new IOException("Unbalanced Gradle build script.");
                blocks.pop();
            } else if (inDependencies && !token.quoted && optionalDeclaration(tokens, i)
                    && statementStart(source, tokens, i)) {
                int last = statementEnd(source, tokens, i);
                removed.add(new int[]{token.start, tokens.get(last).end});
                i = last;
            }
        }
        if (removed.isEmpty()) return content;
        StringBuilder result = new StringBuilder(source);
        for (int i = removed.size() - 1; i >= 0; i--) result.delete(removed.get(i)[0], removed.get(i)[1]);
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean optionalDeclaration(List<Token> tokens, int i) {
        if (OPTIONAL_CONFIGURATIONS.contains(tokens.get(i).text)) return true;
        return tokens.get(i).text.equals("add") && i + 2 < tokens.size()
                && tokens.get(i + 1).text.equals("(") && tokens.get(i + 2).quoted
                && OPTIONAL_CONFIGURATIONS.contains(tokens.get(i + 2).text);
    }

    private static boolean statementStart(String source, List<Token> tokens, int i) {
        if (i == 0) return true;
        Token previous = tokens.get(i - 1);
        return previous.text.equals("{") || previous.text.equals(";")
                || source.substring(previous.end, tokens.get(i).start).contains("\n");
    }

    private static int statementEnd(String source, List<Token> tokens, int start) throws IOException {
        int nesting = 0;
        for (int i = start; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (i > start && nesting == 0) {
                Token previous = tokens.get(i - 1);
                if (!token.quoted && token.text.equals("}")) return i - 1;
                if (source.substring(previous.end, token.start).contains("\n")
                        && !token.text.equals("{") && !token.text.equals(".")) return i - 1;
            }
            if (!token.quoted) {
                if (Set.of("(", "[", "{").contains(token.text)) nesting++;
                if (Set.of(")", "]", "}").contains(token.text)) nesting--;
                if (token.text.equals(";") && nesting == 0) return i;
                if (nesting < 0) throw new IOException("Unbalanced optional Gradle dependency.");
            }
            if (i == tokens.size() - 1 && nesting == 0) return i;
        }
        throw new IOException("Cannot locate the end of an optional Gradle dependency.");
    }

    /** Tokenizes strings/comments so braces or dependency names inside them are never rewritten. */
    private static List<Token> tokenize(String source) throws IOException {
        List<Token> tokens = new ArrayList<>();
        for (int i = 0; i < source.length();) {
            char c = source.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (source.startsWith("//", i)) {
                int end = source.indexOf('\n', i + 2);
                i = end < 0 ? source.length() : end;
                continue;
            }
            if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                if (end < 0) throw new IOException("Unclosed Gradle comment.");
                i = end + 2;
                continue;
            }
            int start = i;
            if (c == '\'' || c == '"') {
                String delimiter = source.startsWith(String.valueOf(c).repeat(3), i)
                        ? String.valueOf(c).repeat(3) : String.valueOf(c);
                i += delimiter.length();
                int valueStart = i;
                while (i < source.length() && !source.startsWith(delimiter, i)) {
                    if (source.charAt(i) == '\\') i++;
                    i++;
                }
                if (i >= source.length()) throw new IOException("Unclosed Gradle string.");
                String value = source.substring(valueStart, i);
                i += delimiter.length();
                tokens.add(new Token(value, start, i, true));
            } else if (Character.isJavaIdentifierStart(c)) {
                while (++i < source.length() && Character.isJavaIdentifierPart(source.charAt(i))) {}
                tokens.add(new Token(source.substring(start, i), start, i, false));
            } else {
                tokens.add(new Token(String.valueOf(c), i, ++i, false));
            }
        }
        return tokens;
    }

    private record Token(String text, int start, int end, boolean quoted) {}
}
