# libtermux.so attach bridge and the workspace PTY bind JNI by class/method name.
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keep class me.rerere.rikkihub.terminal.RemotePtyNative { *; }
-keep class com.termux.terminal.JNI { *; }
-keep class me.rerere.workspace.WorkspacePtyJni { *; }

# Web listener (Netty): runtime reflection that R8 full mode otherwise strips
# (2.6.0–2.8.1 release could not start the web server).
# 1) ServerBootstrap.channel(Class) → ReflectiveChannelFactory → getConstructor().
-keep class io.netty.channel.socket.nio.NioServerSocketChannel { public <init>(); }
# 2) @Sharable (ChannelHandlerAdapter.isSharable), @Skip (ChannelHandlerMask) and generic
#    signatures (TypeParameterMatcher, e.g. Ktor's NettyDirectEncoder on WebSocket upgrade) are read
#    reflectively; full mode keeps these attributes only on kept classes and may merge base classes.
#    Pin the Netty / Ktor-Netty classes that survive shrinking; unused code is still removed.
-keep,allowshrinking,allowobfuscation class io.netty.** { }
-keep,allowshrinking,allowobfuscation class io.ktor.server.netty.** { }
# 3) Netty also looks members up by name (MethodHandles.findStatic, e.g.
#    ConcurrentSkipListIntObjMultimap.acquireFenceFallback in <clinit>, which R8 sees as unused).
#    Keep every member of the Netty classes that ship, unrenamed; unused Netty classes still go.
-keepclassmembers class io.netty.** { *; }

# Web listener (Netty, optional TLS): optional OpenSSL/tcnative, JFR, log4j, LDAP and BlockHound
# integrations are never loaded on Android (TLS runs on the JDK/Conscrypt engine).
-dontwarn io.netty.internal.tcnative.AsyncSSLPrivateKeyMethod
-dontwarn io.netty.internal.tcnative.AsyncTask
-dontwarn io.netty.internal.tcnative.Buffer
-dontwarn io.netty.internal.tcnative.CertificateCallback
-dontwarn io.netty.internal.tcnative.CertificateCompressionAlgo
-dontwarn io.netty.internal.tcnative.CertificateVerifier
-dontwarn io.netty.internal.tcnative.Library
-dontwarn io.netty.internal.tcnative.ResultCallback
-dontwarn io.netty.internal.tcnative.SSL
-dontwarn io.netty.internal.tcnative.SSLContext
-dontwarn io.netty.internal.tcnative.SSLPrivateKeyMethod
-dontwarn io.netty.internal.tcnative.SSLSession
-dontwarn io.netty.internal.tcnative.SSLSessionCache
-dontwarn io.netty.internal.tcnative.SessionTicketKey
-dontwarn io.netty.internal.tcnative.SniHostNameMatcher
-dontwarn javax.naming.ldap.LdapName
-dontwarn javax.naming.ldap.Rdn
-dontwarn jdk.jfr.Category
-dontwarn jdk.jfr.DataAmount
-dontwarn jdk.jfr.Description
-dontwarn jdk.jfr.Enabled
-dontwarn jdk.jfr.Event
-dontwarn jdk.jfr.FlightRecorder
-dontwarn jdk.jfr.Label
-dontwarn jdk.jfr.MemoryAddress
-dontwarn jdk.jfr.Name
-dontwarn org.apache.log4j.Level
-dontwarn org.apache.log4j.Logger
-dontwarn org.apache.log4j.Priority
-dontwarn org.apache.logging.log4j.Level
-dontwarn org.apache.logging.log4j.LogManager
-dontwarn org.apache.logging.log4j.Logger
-dontwarn org.apache.logging.log4j.message.MessageFactory
-dontwarn org.apache.logging.log4j.spi.ExtendedLogger
-dontwarn org.apache.logging.log4j.spi.ExtendedLoggerWrapper
-dontwarn reactor.blockhound.BlockHound$Builder
-dontwarn reactor.blockhound.integration.BlockHoundIntegration

# JSch (SSH / SFTP remote workspace): reflection-loaded algorithm, auth and channel classes.
# Do NOT keep org.bouncycastle.** broadly so R8 shakes out unused BC ciphers/algorithms.
-keep class com.jcraft.jsch.** { *; }
-dontwarn org.newsclub.net.unix.**
-dontwarn com.sun.jna.**
-dontwarn javax.security.sasl.**
-dontwarn org.ietf.jgss.**

# ONNX Runtime Android (offline PaddleOCR): JNI classes referenced from libonnxruntime4j_jni.so.
-keep class ai.onnxruntime.** { *; }

# QuickJS-kt Android (Codemode): JNI classes referenced from libquickjs.so (consumer rules omit MemoryUsage).
-keep class com.dokar.quickjs.MemoryUsage { *; }
-keep class com.dokar.quickjs.QuickJs { *; }
-keep class com.dokar.quickjs.QuickJsException { *; }
-keep class com.dokar.quickjs.QuickJsInterruptedException { *; }
-keep class com.dokar.quickjs.binding.JsFunction { *; }
-keep class com.dokar.quickjs.binding.JsObject { *; }
-keep class com.dokar.quickjs.binding.JsProperty { *; }

# LAN sync (bctls TLS 1.3 + Ed25519 / X25519 / PKCS12 / X.509):
# BouncyCastleProvider loads $Mappings and SPI classes reflectively by name; keep only the
# families needed for TLS 1.3, Ed25519/EC/RSA peer certs, and PKCS12 keystores.
-keep class org.bouncycastle.jsse.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EdEC$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.ec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DH$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dh.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.PKCS12$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.pkcs12.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384$** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ChaCha { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ChaCha$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Poly1305 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Poly1305$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DESede { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DESede$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF1 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF1$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2$** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12$** { *; }
-keep class org.bouncycastle.jcajce.provider.drbg.DRBG { *; }
-keep class org.bouncycastle.jcajce.provider.drbg.DRBG$** { *; }
-dontwarn org.bouncycastle.jsse.provider.ProvSSLParameters
-dontwarn javax.naming.**

# :ai is a shared JVM library; JvmImageCodec uses JDK image APIs on desktop only while Android installs AndroidImageCodec
-dontwarn java.awt.**
-dontwarn javax.imageio.**
