package dev.spillway.worker.model;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class WordPieceTokenizerTest {

    private static final Map<String, Integer> TINY_VOCAB = Map.ofEntries(
            Map.entry("[PAD]", 0),
            Map.entry("[UNK]", 1),
            Map.entry("[CLS]", 2),
            Map.entry("[SEP]", 3),
            Map.entry("hello", 4),
            Map.entry(",", 5),
            Map.entry("play", 6),
            Map.entry("##ing", 7),
            Map.entry("cafe", 8),
            Map.entry("world", 9)
    );

    @Test
    void encodesPunctuationAccentsAndSubwords() {
        WordPieceTokenizer tokenizer = new WordPieceTokenizer(TINY_VOCAB, 16);

        WordPieceTokenizer.EncodedInput encoded = tokenizer.encode("Hello, Café playing!");

        // [CLS] hello , cafe play ##ing [UNK] [SEP]
        assertArrayEquals(new long[]{2, 4, 5, 8, 6, 7, 1, 3}, encoded.inputIds());
        assertArrayEquals(new long[]{1, 1, 1, 1, 1, 1, 1, 1}, encoded.attentionMask());
        assertArrayEquals(new long[]{0, 0, 0, 0, 0, 0, 0, 0}, encoded.tokenTypeIds());
    }

    @Test
    void truncatesToMaxSequenceLengthKeepingSpecialTokens() {
        WordPieceTokenizer tokenizer = new WordPieceTokenizer(TINY_VOCAB, 5);

        WordPieceTokenizer.EncodedInput encoded = tokenizer.encode("hello world hello world");

        assertEquals(5, encoded.inputIds().length);
        assertEquals(2, encoded.inputIds()[0]);
        assertEquals(3, encoded.inputIds()[4]);
    }
}
