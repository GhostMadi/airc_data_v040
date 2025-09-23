Pod::Spec.new do |s|
  s.name             = 'airc_data'
  s.version          = '0.4.0'
  s.summary          = 'Offline P2P over BLE with E2E, store-and-forward (Flutter plugin)'
  s.description      = <<-DESC
A Flutter plugin that provides offline P2P (BLE) messaging with ACKs, retries, groups,
optional E2E (ECDH + AES-GCM), store-and-forward, and basic file transfer.
  DESC
  s.homepage         = 'https://example.com/airc_data'
  s.license          = { :type => 'MIT', :file => 'LICENSE' }
  s.author           = { 'Airc' => 'dev@example.com' }

  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*'
  s.platform         = :ios, '12.0'
  s.swift_version    = '5.0'

  s.dependency 'Flutter'
  s.static_framework = true

  # Flutter.framework is vendored by the app; tell CocoaPods not to strip it.
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES', 'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386' }
  s.user_target_xcconfig = { 'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386' }
end
