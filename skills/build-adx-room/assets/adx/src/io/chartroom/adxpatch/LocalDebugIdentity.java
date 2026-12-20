package io.chartroom.adxpatch;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Date;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.TBSCertificate;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;

final class LocalDebugIdentity {
    private static final String WRAPPING_ALIAS = "adx-local-debug-storage-v1";
    private static final int FILE_VERSION = 1;
    private static final int IV_SIZE = 12;
    private static final long DAY = 24L * 60 * 60 * 1000;

    final PrivateKey key;
    final Certificate certificate;

    private LocalDebugIdentity(PrivateKey key, Certificate certificate) {
        this.key = key;
        this.certificate = certificate;
    }

    static synchronized LocalDebugIdentity load(Context context) throws Exception {
        AtomicFile file = new AtomicFile(new File(context.getNoBackupFilesDir(), "adx-local-debug-identity"));
        SecretKey wrappingKey = wrappingKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        if (file.getBaseFile().isFile()) {
            byte[] saved = file.readFully();
            if (saved.length < 1 + IV_SIZE + 16 || saved.length > 16 * 1024 || saved[0] != FILE_VERSION) {
                throw new IOException("本机配对凭据无法读取");
            }
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey, new GCMParameterSpec(128, saved, 1, IV_SIZE));
            byte[] clear = cipher.doFinal(saved, 1 + IV_SIZE, saved.length - 1 - IV_SIZE);
            try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(clear))) {
                int keyBytes = input.readUnsignedShort();
                if (keyBytes == 0 || keyBytes >= input.available()) throw new IOException("本机配对凭据无效");
                byte[] encodedKey = new byte[keyBytes];
                input.readFully(encodedKey);
                PrivateKey key;
                try {
                    key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encodedKey));
                } finally {
                    Arrays.fill(encodedKey, (byte) 0);
                }
                Certificate certificate = CertificateFactory.getInstance("X.509").generateCertificate(input);
                return new LocalDebugIdentity(key, certificate);
            } finally {
                Arrays.fill(clear, (byte) 0);
            }
        }

        // The bundled TLS provider requires a software RSA key for ADB's TLS signatures.
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        KeyPair keys = rsa.generateKeyPair();
        Certificate certificate = certificate(keys);
        ByteArrayOutputStream clear = new ByteArrayOutputStream();
        byte[] encodedKey = keys.getPrivate().getEncoded();
        try (DataOutputStream output = new DataOutputStream(clear)) {
            output.writeShort(encodedKey.length);
            output.write(encodedKey);
            output.write(certificate.getEncoded());
        } finally {
            Arrays.fill(encodedKey, (byte) 0);
        }
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey);
        byte[] iv = cipher.getIV();
        if (iv.length != IV_SIZE) throw new IOException("配对凭据加密失败");
        byte[] contents = clear.toByteArray();
        byte[] encrypted;
        try { encrypted = cipher.doFinal(contents); }
        finally { Arrays.fill(contents, (byte) 0); }
        FileOutputStream output = file.startWrite();
        try {
            output.write(FILE_VERSION);
            output.write(iv);
            output.write(encrypted);
            file.finishWrite(output);
        } catch (IOException error) {
            file.failWrite(output);
            throw error;
        }
        return new LocalDebugIdentity(keys.getPrivate(), certificate);
    }

    private static SecretKey wrappingKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(WRAPPING_ALIAS)) return (SecretKey) store.getKey(WRAPPING_ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(WRAPPING_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private static Certificate certificate(KeyPair keys) throws Exception {
        X500Name subject = new X500Name("CN=AstroDX Local Import");
        AlgorithmIdentifier algorithm = new AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption,
                DERNull.INSTANCE);
        long now = System.currentTimeMillis();
        V3TBSCertificateGenerator body = new V3TBSCertificateGenerator();
        body.setSubject(subject);
        body.setIssuer(subject);
        body.setSerialNumber(new ASN1Integer(new BigInteger(96, new SecureRandom()).add(BigInteger.ONE)));
        body.setSignature(algorithm);
        body.setStartDate(new Time(new Date(now - DAY)));
        body.setEndDate(new Time(new Date(now + 3650L * DAY)));
        body.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(keys.getPublic().getEncoded()));
        TBSCertificate signedBody = body.generateTBSCertificate();
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keys.getPrivate());
        signature.update(signedBody.getEncoded());
        byte[] encoded = new DERSequence(new org.bouncycastle.asn1.ASN1Encodable[]{
                signedBody, algorithm, new DERBitString(signature.sign())}).getEncoded();
        return CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(encoded));
    }
}
