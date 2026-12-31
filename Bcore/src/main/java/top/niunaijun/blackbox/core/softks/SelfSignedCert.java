package top.niunaijun.blackbox.core.softks;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;

/**
 * The certificate keystore2 returns for a generated RSA/EC key: self-signed by the key itself,
 * with the subject, serial and validity the app asked for (KeyGenParameterSpec), no extensions
 * and no attestation (attestation requests never come to the software keystore).
 */
final class SelfSignedCert {
    private SelfSignedCert() {}

    static final String RSA_SHA256 = "1.2.840.113549.1.1.11";
    static final String ECDSA_SHA256 = "1.2.840.10045.4.3.2";

    /** CN=Android Keystore Key, KeyMint's default subject. */
    static byte[] defaultSubject() {
        return Der.seq(Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8("Android Keystore Key"))));
    }

    static byte[] build(PublicKey pub, PrivateKey signer, byte[] subject, BigInteger serial, long notBefore, long notAfter)
            throws GeneralSecurityException {
        byte[] name = subject != null && subject.length > 0 ? subject : defaultSubject();
        return signed(pub, signer, name, name, serial, notBefore, notAfter, null);
    }

    static byte[] signed(PublicKey pub, PrivateKey signer, byte[] subject, byte[] issuer, BigInteger serial,
                         long notBefore, long notAfter, byte[] extensions) throws GeneralSecurityException {
        boolean ec = signer instanceof ECPrivateKey;
        byte[] alg = ec ? Der.seq(Der.oid(ECDSA_SHA256)) : Der.seq(Der.oid(RSA_SHA256), Der.nul());
        byte[] tbs = Der.seq(
                Der.explicit(0, Der.integer(BigInteger.valueOf(2))),
                Der.integer(serial != null && serial.signum() > 0 ? serial : BigInteger.ONE),
                alg,
                issuer,
                Der.seq(Der.time(notBefore), Der.time(notAfter)),
                subject,
                pub.getEncoded(),
                extensions == null ? new byte[0] : Der.explicit(3, extensions));
        Signature s = Jca.signature(ec ? "SHA256withECDSA" : "SHA256withRSA");
        s.initSign(signer);
        s.update(tbs);
        return Der.seq(tbs, alg, Der.bitString(s.sign()));
    }

    /** Android's key attestation extension (KeyDescription). */
    static final String KEY_DESCRIPTION_OID = "1.3.6.1.4.1.11129.2.1.17";
    static final String LOCAL_CA = "Hamzad Software Attestation";

    /**
     * 0.2.44: an attestation-requested key made in software. Returns {leaf, chain}: the leaf is the
     * key's certificate with Android's KeyDescription extension (the app's challenge, security level
     * SOFTWARE for both attestation and KeyMint: honest, never claims hardware), signed by a local CA
     * made for this key; chain = that CA's self-signed certificate. The chain verifies on its own,
     * but its root is not Google's, so a server that requires a hardware-backed Google root refuses it.
     */
    static byte[][] attested(PublicKey pub, byte[] subject, BigInteger serial, long notBefore, long notAfter,
                             byte[] challenge) throws GeneralSecurityException {
        KeyPairGenerator g = Jca.keyPairGenerator("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair ca = g.generateKeyPair();
        byte[] caName = Der.seq(Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8(LOCAL_CA))));
        byte[] caCert = signed(ca.getPublic(), ca.getPrivate(), caName, caName, BigInteger.ONE, notBefore, notAfter, null);
        byte[] desc = Der.seq(
                Der.integer(BigInteger.valueOf(100)),          // attestationVersion (KeyMint 1.0)
                Der.tlv(0x0A, new byte[]{0}),                  // attestationSecurityLevel: Software
                Der.integer(BigInteger.valueOf(100)),          // keyMintVersion
                Der.tlv(0x0A, new byte[]{0}),                  // keyMintSecurityLevel: Software
                Der.tlv(0x04, challenge == null ? new byte[0] : challenge),
                Der.tlv(0x04, new byte[0]),                    // uniqueId
                Der.seq(),                                     // softwareEnforced
                Der.seq());                                    // hardwareEnforced
        byte[] ext = Der.seq(Der.seq(Der.oid(KEY_DESCRIPTION_OID), Der.tlv(0x04, desc)));
        byte[] name = subject != null && subject.length > 0 ? subject : defaultSubject();
        byte[] leaf = signed(pub, ca.getPrivate(), name, caName, serial, notBefore, notAfter, ext);
        return new byte[][]{leaf, caCert};
    }
}
