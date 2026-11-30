package ghidracopilot.ai;

import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import ghidra.util.Msg;

/**
 * Builds an {@link SSLContext} for outbound AI-provider HTTPS calls.
 * <p>
 * Ghidra replaces the JVM default {@code SSLContext} with one backed by its own trust
 * store ({@code ghidra.cacerts}), which may not contain the roots used by Azure endpoints.
 * {@code java.net.http.HttpClient} uses that default, while Netty-based SDK clients use the
 * JDK trust store directly; this context restores the latter behaviour and, on Windows, also
 * trusts the OS root store (covers corporate TLS inspection CAs).
 */
final class JdkTrustSslContext {

	private JdkTrustSslContext() {
	}

	static SSLContext create() {
		List<X509TrustManager> managers = new ArrayList<>();
		addTrustManagers(managers, null);
		if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
			try {
				KeyStore windowsRoot = KeyStore.getInstance("Windows-ROOT");
				windowsRoot.load(null, null);
				addTrustManagers(managers, windowsRoot);
			}
			catch (Exception ex) {
				Msg.debug(JdkTrustSslContext.class, "Windows-ROOT trust store unavailable: " + ex.getMessage());
			}
		}
		try {
			SSLContext context = SSLContext.getInstance("TLS");
			context.init(null, new TrustManager[] { new CompositeTrustManager(managers) }, null);
			return context;
		}
		catch (Exception ex) {
			Msg.warn(JdkTrustSslContext.class, "Falling back to default SSLContext: " + ex.getMessage());
			try {
				return SSLContext.getDefault();
			}
			catch (Exception inner) {
				throw new IllegalStateException("No usable SSLContext", inner);
			}
		}
	}

	private static void addTrustManagers(List<X509TrustManager> out, KeyStore keyStore) {
		try {
			TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
			factory.init(keyStore);
			for (TrustManager tm : factory.getTrustManagers()) {
				if (tm instanceof X509TrustManager x509) {
					out.add(x509);
				}
			}
		}
		catch (Exception ex) {
			Msg.debug(JdkTrustSslContext.class, "Trust manager init failed: " + ex.getMessage());
		}
	}

	/** Accepts a server chain if any delegate trust manager accepts it. */
	private static final class CompositeTrustManager implements X509TrustManager {
		private final List<X509TrustManager> delegates;

		CompositeTrustManager(List<X509TrustManager> delegates) {
			this.delegates = List.copyOf(delegates);
		}

		@Override
		public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
			CertificateException last = null;
			for (X509TrustManager delegate : delegates) {
				try {
					delegate.checkServerTrusted(chain, authType);
					return;
				}
				catch (CertificateException ex) {
					last = ex;
				}
			}
			throw last != null ? last : new CertificateException("No trust managers available");
		}

		@Override
		public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
			CertificateException last = null;
			for (X509TrustManager delegate : delegates) {
				try {
					delegate.checkClientTrusted(chain, authType);
					return;
				}
				catch (CertificateException ex) {
					last = ex;
				}
			}
			throw last != null ? last : new CertificateException("No trust managers available");
		}

		@Override
		public X509Certificate[] getAcceptedIssuers() {
			return delegates.stream()
					.flatMap(d -> java.util.Arrays.stream(d.getAcceptedIssuers()))
					.toArray(X509Certificate[]::new);
		}
	}
}
