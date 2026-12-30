package werger.adapters.dengjen;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import io.grpc.MethodDescriptor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The few messages of dengjen's {@code dengjen_grpc.proto} that Werger uses, encoded by hand. Generating the whole
 * service would add a protoc build step for a few messages; the field numbers below are the proto's.
 */
final class DengjenProto {
    /** {@code SynthesisMode.MODE_LAZY}: one sentence at a time, which is all a test sentence needs. */
    static final int MODE_LAZY = 1;

    /** {@code LoadVoice(VoiceConfigLocation) returns (VoiceDescriptor)}. */
    static final MethodDescriptor<String, Voice> LOAD_VOICE = MethodDescriptor.<String, Voice>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("dengjen_grpc.DengjenGrpc/LoadVoice")
            .setRequestMarshaller(marshaller(DengjenProto::encodeVoiceLocation, DengjenProto::decodeVoiceLocation))
            .setResponseMarshaller(marshaller(DengjenProto::encodeVoice, DengjenProto::decodeVoice))
            .build();

    /** {@code SynthesizeUtterance(SynthesisRequest) returns (stream SynthesisChunk)}. */
    static final MethodDescriptor<Utterance, byte[]> SYNTHESIZE = MethodDescriptor.<Utterance, byte[]>newBuilder()
            .setType(MethodDescriptor.MethodType.SERVER_STREAMING)
            .setFullMethodName("dengjen_grpc.DengjenGrpc/SynthesizeUtterance")
            .setRequestMarshaller(marshaller(DengjenProto::encodeUtterance, DengjenProto::decodeUtterance))
            .setResponseMarshaller(marshaller(DengjenProto::encodeChunk, DengjenProto::decodeChunk))
            .build();

    /** {@code ListInstalledVoices(Empty) returns (InstalledVoiceList)}. */
    static final MethodDescriptor<Empty, List<Installed>> LIST_INSTALLED =
            MethodDescriptor.<Empty, List<Installed>>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("dengjen_grpc.DengjenGrpc/ListInstalledVoices")
                    .setRequestMarshaller(marshaller((_, _) -> {}, _ -> Empty.INSTANCE))
                    .setResponseMarshaller(marshaller(DengjenProto::encodeInstalled, DengjenProto::decodeInstalled))
                    .build();

    /**
     * A loaded voice: {@code VoiceDescriptor.voice_key}, its {@code AudioFormat} and its sound set.
     *
     * @param key the voice key
     * @param sampleRate samples per second
     * @param channels interleaved channels
     * @param sampleWidth bytes per sample
     * @param soundSet the phoneme symbols the voice accepts; empty when it lists none
     */
    record Voice(String key, int sampleRate, int channels, int sampleWidth, Set<String> soundSet) {
        Voice {
            soundSet = Set.copyOf(soundSet);
        }

        Voice(String key, int sampleRate, int channels, int sampleWidth) {
            this(key, sampleRate, channels, sampleWidth, Set.of());
        }
    }

    /**
     * A {@code SynthesisRequest} without prosody. It carries either text or phonemes.
     *
     * @param voiceKey the loaded voice
     * @param text what to say; empty when the request carries phonemes
     * @param mode a {@code SynthesisMode} number
     * @param phonemes the symbols of one utterance, joined, with a space between words
     */
    record Utterance(String voiceKey, String text, int mode, Optional<String> phonemes) {
        Utterance(String voiceKey, String text, int mode) {
            this(voiceKey, text, mode, Optional.empty());
        }

        static Utterance ofPhonemes(String voiceKey, String phonemes) {
            return new Utterance(voiceKey, "", 0, Optional.of(phonemes));
        }
    }

    /** {@code google.protobuf.Empty}, or the engine's own empty message: no fields. */
    enum Empty {
        INSTANCE
    }

    /**
     * An {@code InstalledVoiceInfo}: the key a voice is installed under, not the key {@code LoadVoice} returns.
     *
     * @param key the installed key
     * @param modelType the directory of the voice's model type
     * @param language the voice's language
     */
    record Installed(String key, String modelType, String language) {}

    private DengjenProto() {}

    /** Writes one message's fields. */
    @FunctionalInterface
    interface Writer<T> {
        /**
         * Writes {@code value}'s fields.
         *
         * @param value the message
         * @param out where to write
         * @throws IOException if writing fails
         */
        void write(T value, CodedOutputStream out) throws IOException;
    }

    /** Reads one message. */
    @FunctionalInterface
    private interface Reader<T> {
        /**
         * Reads a message.
         *
         * @param in the encoded message
         * @return the message
         * @throws IOException if the bytes are not a valid message
         */
        T read(CodedInputStream in) throws IOException;
    }

    /**
     * A gRPC marshaller from a writer and a reader.
     *
     * @param writer encodes a message
     * @param reader decodes a message
     * @param <T> the message type
     * @return the marshaller
     */
    private static <T> MethodDescriptor.Marshaller<T> marshaller(Writer<T> writer, Reader<T> reader) {
        return new MethodDescriptor.Marshaller<>() {
            @Override
            public InputStream stream(T value) {
                return new ByteArrayInputStream(encode(value, writer));
            }

            @Override
            public T parse(InputStream stream) {
                try {
                    return reader.read(CodedInputStream.newInstance(stream));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        };
    }

    /**
     * Encodes a message to bytes.
     *
     * @param value the message
     * @param writer its encoder
     * @param <T> the message type
     * @return the encoded message
     */
    static <T> byte[] encode(T value, Writer<T> writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            CodedOutputStream out = CodedOutputStream.newInstance(bytes);
            writer.write(value, out);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@code VoiceConfigLocation { string path = 1; }}.
     *
     * @param path the voice config path on the engine's machine
     * @param out where to write
     * @throws IOException if writing fails
     */
    static void encodeVoiceLocation(String path, CodedOutputStream out) throws IOException {
        out.writeString(1, path);
    }

    /**
     * Reads a {@code VoiceConfigLocation}.
     *
     * @param in the encoded message
     * @return the path
     * @throws IOException if the bytes are not a valid message
     */
    static String decodeVoiceLocation(CodedInputStream in) throws IOException {
        String path = "";
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            if (WireFormat.getTagFieldNumber(tag) == 1) {
                path = in.readStringRequireUtf8();
            } else {
                in.skipField(tag);
            }
        }
        return path;
    }

    /**
     * Writes a {@code VoiceDescriptor} with its key (1), audio format (4) and sound set (8).
     *
     * @param voice the voice
     * @param out where to write
     * @throws IOException if writing fails
     */
    static void encodeVoice(Voice voice, CodedOutputStream out) throws IOException {
        out.writeString(1, voice.key());
        out.writeTag(4, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        byte[] format = encode(voice, (v, o) -> {
            o.writeUInt32(1, v.sampleRate());
            o.writeUInt32(2, v.channels());
            o.writeUInt32(3, v.sampleWidth());
        });
        out.writeUInt32NoTag(format.length);
        out.writeRawBytes(format);
        for (String symbol : voice.soundSet()) {
            out.writeString(8, symbol);
        }
    }

    /**
     * Reads a {@code VoiceDescriptor}'s key, audio format and sound set, skipping the other fields.
     *
     * @param in the encoded message
     * @return the voice
     * @throws IOException if the bytes are not a valid message
     */
    static Voice decodeVoice(CodedInputStream in) throws IOException {
        String key = "";
        int[] format = {0, 0, 0};
        Set<String> soundSet = new HashSet<>();
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (WireFormat.getTagFieldNumber(tag)) {
                case 1 -> key = in.readStringRequireUtf8();
                case 4 -> {
                    int limit = in.pushLimit(in.readRawVarint32());
                    format = decodeAudioFormat(in);
                    in.popLimit(limit);
                }
                case 8 -> soundSet.add(in.readStringRequireUtf8());
                default -> in.skipField(tag);
            }
        }
        return new Voice(key, format[0], format[1], format[2], soundSet);
    }

    /**
     * Reads an {@code AudioFormat}: sample rate (1), channels (2) and sample width (3).
     *
     * @param in the encoded message, limited to its length
     * @return the three fields in field order, zero when absent
     * @throws IOException if the bytes are not a valid message
     */
    private static int[] decodeAudioFormat(CodedInputStream in) throws IOException {
        int[] format = {0, 0, 0};
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            int field = WireFormat.getTagFieldNumber(tag);
            if (field >= 1 && field <= 3 && WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_VARINT) {
                format[field - 1] = in.readUInt32();
            } else {
                in.skipField(tag);
            }
        }
        return format;
    }

    /**
     * Writes a {@code SynthesisRequest}: voice key (1), text (2), mode (4) and phonemes (6). Empty text and the default
     * mode are left out.
     *
     * @param utterance the request
     * @param out where to write
     * @throws IOException if writing fails
     */
    static void encodeUtterance(Utterance utterance, CodedOutputStream out) throws IOException {
        out.writeString(1, utterance.voiceKey());
        if (!utterance.text().isEmpty()) {
            out.writeString(2, utterance.text());
        }
        if (utterance.mode() != 0) {
            out.writeEnum(4, utterance.mode());
        }
        if (utterance.phonemes().isPresent()) {
            out.writeString(6, utterance.phonemes().get());
        }
    }

    /**
     * Reads a {@code SynthesisRequest}'s voice key, text, mode and phonemes.
     *
     * @param in the encoded message
     * @return the request
     * @throws IOException if the bytes are not a valid message
     */
    static Utterance decodeUtterance(CodedInputStream in) throws IOException {
        String voiceKey = "";
        String text = "";
        int mode = 0;
        Optional<String> phonemes = Optional.empty();
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (WireFormat.getTagFieldNumber(tag)) {
                case 1 -> voiceKey = in.readStringRequireUtf8();
                case 2 -> text = in.readStringRequireUtf8();
                case 4 -> mode = in.readEnum();
                case 6 -> phonemes = Optional.of(in.readStringRequireUtf8());
                default -> in.skipField(tag);
            }
        }
        return new Utterance(voiceKey, text, mode, phonemes);
    }

    static void encodeInstalled(List<Installed> voices, CodedOutputStream out) throws IOException {
        for (Installed voice : voices) {
            out.writeByteArray(1, encode(voice, DengjenProto::encodeInstalledVoice));
        }
    }

    private static void encodeInstalledVoice(Installed voice, CodedOutputStream out) throws IOException {
        out.writeString(1, voice.key());
        out.writeString(2, voice.modelType());
        out.writeString(4, voice.language());
    }

    static List<Installed> decodeInstalled(CodedInputStream in) throws IOException {
        List<Installed> voices = new ArrayList<>();
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            if (WireFormat.getTagFieldNumber(tag) == 1) {
                int limit = in.pushLimit(in.readRawVarint32());
                voices.add(decodeInstalledVoice(in));
                in.popLimit(limit);
            } else {
                in.skipField(tag);
            }
        }
        return List.copyOf(voices);
    }

    private static Installed decodeInstalledVoice(CodedInputStream in) throws IOException {
        String key = "";
        String modelType = "";
        String language = "";
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            switch (WireFormat.getTagFieldNumber(tag)) {
                case 1 -> key = in.readStringRequireUtf8();
                case 2 -> modelType = in.readStringRequireUtf8();
                case 4 -> language = in.readStringRequireUtf8();
                default -> in.skipField(tag);
            }
        }
        return new Installed(key, modelType, language);
    }

    /**
     * Writes a {@code SynthesisChunk}'s audio bytes (1).
     *
     * @param audio the PCM bytes
     * @param out where to write
     * @throws IOException if writing fails
     */
    static void encodeChunk(byte[] audio, CodedOutputStream out) throws IOException {
        out.writeBytes(1, ByteString.copyFrom(audio));
    }

    /**
     * Reads a {@code SynthesisChunk}'s audio bytes, skipping the real-time factor.
     *
     * @param in the encoded message
     * @return the PCM bytes
     * @throws IOException if the bytes are not a valid message
     */
    static byte[] decodeChunk(CodedInputStream in) throws IOException {
        byte[] audio = new byte[0];
        for (int tag = in.readTag(); tag != 0; tag = in.readTag()) {
            if (WireFormat.getTagFieldNumber(tag) == 1) {
                audio = in.readByteArray();
            } else {
                in.skipField(tag);
            }
        }
        return audio;
    }
}
