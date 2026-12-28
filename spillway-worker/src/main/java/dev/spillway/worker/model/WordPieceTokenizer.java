package dev.spillway.worker.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal pure-Java BERT uncased WordPiece tokenizer compatible with all-MiniLM-L6-v2.
 * Avoids extra native JNI tokenizer dependencies across macOS ARM64 and Linux ARM64.
 */
public final class WordPieceTokenizer {

    private static final int MAX_INPUT_CHARS_PER_WORD = 100;

    private final Map<String, Integer> vocab;
    private final int unkId;
    private final int clsId;
    private final int sepId;
    private final int maxSequenceLength;

    public WordPieceTokenizer(Path vocabPath, int maxSequenceLength) throws IOException {
        if (maxSequenceLength < 3) {
            throw new IllegalArgumentException("maxSequenceLength must be >= 3, got " + maxSequenceLength);
        }
        this.vocab = loadVocab(vocabPath);
        this.unkId = requireToken("[UNK]");
        this.clsId = requireToken("[CLS]");
        this.sepId = requireToken("[SEP]");
        this.maxSequenceLength = maxSequenceLength;
    }

    WordPieceTokenizer(Map<String, Integer> vocab, int maxSequenceLength) {
        if (maxSequenceLength < 3) {
            throw new IllegalArgumentException("maxSequenceLength must be >= 3, got " + maxSequenceLength);
        }
        this.vocab = Map.copyOf(vocab);
        this.unkId = requireToken("[UNK]");
        this.clsId = requireToken("[CLS]");
        this.sepId = requireToken("[SEP]");
        this.maxSequenceLength = maxSequenceLength;
    }

    public EncodedInput encode(String text) {
        List<Integer> tokenIds = new ArrayList<>();
        tokenIds.add(clsId);

        int maxContentTokens = maxSequenceLength - 2;
        if (text != null && !text.isEmpty()) {
            for (String word : basicTokenize(text)) {
                if (tokenIds.size() - 1 >= maxContentTokens) {
                    break;
                }
                List<Integer> subwords = wordPieceTokenize(word);
                for (int id : subwords) {
                    if (tokenIds.size() - 1 >= maxContentTokens) {
                        break;
                    }
                    tokenIds.add(id);
                }
            }
        }

        tokenIds.add(sepId);

        int len = tokenIds.size();
        long[] inputIds = new long[len];
        long[] attentionMask = new long[len];
        long[] tokenTypeIds = new long[len];
        for (int i = 0; i < len; i++) {
            inputIds[i] = tokenIds.get(i);
            attentionMask[i] = 1L;
            tokenTypeIds[i] = 0L;
        }
        return new EncodedInput(inputIds, attentionMask, tokenTypeIds);
    }

    List<String> basicTokenize(String text) {
        String cleaned = stripControlChars(text);
        String normalized = stripAccents(cleaned.toLowerCase(Locale.ROOT));

        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt(i);
            int charCount = Character.charCount(cp);

            if (isWhitespace(cp)) {
                flush(current, tokens);
            } else if (isPunctuation(cp)) {
                flush(current, tokens);
                tokens.add(new String(Character.toChars(cp)));
            } else {
                current.appendCodePoint(cp);
            }
            i += charCount;
        }
        flush(current, tokens);
        return tokens;
    }

    private List<Integer> wordPieceTokenize(String word) {
        if (word.length() > MAX_INPUT_CHARS_PER_WORD) {
            return List.of(unkId);
        }

        List<Integer> subwords = new ArrayList<>();
        int start = 0;
        while (start < word.length()) {
            int end = word.length();
            Integer matchedId = null;

            while (start < end) {
                String slice = word.substring(start, end);
                String candidate = (start > 0) ? "##" + slice : slice;
                Integer id = vocab.get(candidate);
                if (id != null) {
                    matchedId = id;
                    break;
                }
                end--;
            }

            if (matchedId == null) {
                return List.of(unkId);
            }
            subwords.add(matchedId);
            start = end;
        }
        return subwords;
    }

    private static Map<String, Integer> loadVocab(Path vocabPath) throws IOException {
        List<String> lines = Files.readAllLines(vocabPath, StandardCharsets.UTF_8);
        Map<String, Integer> map = new HashMap<>(lines.size() * 2);
        int index = 0;
        for (String line : lines) {
            if (!line.isEmpty()) {
                map.put(line, index);
            }
            index++;
        }
        return map;
    }

    private int requireToken(String token) {
        Integer id = vocab.get(token);
        if (id == null) {
            throw new IllegalArgumentException("Required special token missing from vocab: " + token);
        }
        return id;
    }

    private static String stripControlChars(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0 || cp == 0xFFFD) {
                continue;
            }
            if (isWhitespace(cp)) {
                sb.append(' ');
            } else if (!Character.isISOControl(cp)) {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    private static String stripAccents(String text) {
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(decomposed.length());
        for (int i = 0; i < decomposed.length(); ) {
            int cp = decomposed.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) != Character.NON_SPACING_MARK) {
                sb.appendCodePoint(cp);
            }
        }
        return sb.toString();
    }

    private static boolean isWhitespace(int cp) {
        return cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r' || Character.isSpaceChar(cp);
    }

    private static boolean isPunctuation(int cp) {
        if ((cp >= 33 && cp <= 47) || (cp >= 58 && cp <= 64)
                || (cp >= 91 && cp <= 96) || (cp >= 123 && cp <= 126)) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.CONNECTOR_PUNCTUATION
                || type == Character.DASH_PUNCTUATION
                || type == Character.END_PUNCTUATION
                || type == Character.FINAL_QUOTE_PUNCTUATION
                || type == Character.INITIAL_QUOTE_PUNCTUATION
                || type == Character.OTHER_PUNCTUATION
                || type == Character.START_PUNCTUATION;
    }

    private static void flush(StringBuilder current, List<String> tokens) {
        if (!current.isEmpty()) {
            tokens.add(current.toString());
            current.setLength(0);
        }
    }

    public record EncodedInput(long[] inputIds, long[] attentionMask, long[] tokenTypeIds) {
    }
}
