// !$*UTF8*$!
{
    archiveVersion = 1;
    classes = {};
    objectVersion = 56;
    objects = {
        110000000000000000000001 = {
            isa = PBXProject;
            attributes = { BuildIndependentTargetsInParallel = YES; };
            buildConfigurationList = 110000000000000000000010;
            compatibilityVersion = "Xcode 14.0";
            developmentRegion = en;
            knownRegions = (en, Base);
            mainGroup = 110000000000000000000002;
            productRefGroup = 110000000000000000000003;
            projectDirPath = "";
            projectRoot = "";
            targets = (110000000000000000000004);
        };
        110000000000000000000002 = {
            isa = PBXGroup;
            children = (
                110000000000000000000005,
                110000000000000000000006,
                110000000000000000000017,
                110000000000000000000003,
            );
            sourceTree = "<group>";
        };
        110000000000000000000003 = {
            isa = PBXGroup;
            children = (110000000000000000000007);
            name = Products;
            sourceTree = "<group>";
        };
        110000000000000000000004 = {
            isa = PBXNativeTarget;
            buildConfigurationList = 110000000000000000000011;
            buildPhases = (110000000000000000000008, 110000000000000000000009);
            buildRules = ();
            dependencies = ();
            name = @AppPrefix@;
            productName = @AppPrefix@;
            productReference = 110000000000000000000007;
            productType = "com.apple.product-type.application";
        };
        110000000000000000000005 = { isa = PBXFileReference; lastKnownFileType = sourcecode.swift; path = Sources/@AppPrefix@App.swift; sourceTree = "<group>"; };
        110000000000000000000006 = { isa = PBXFileReference; lastKnownFileType = text.plist.xml; path = Info.plist; sourceTree = "<group>"; };
        110000000000000000000007 = { isa = PBXFileReference; explicitFileType = wrapper.application; path = @AppPrefix@.app; sourceTree = BUILT_PRODUCTS_DIR; };
        110000000000000000000008 = {
            isa = PBXShellScriptBuildPhase;
            alwaysOutOfDate = 1;
            buildActionMask = 2147483647;
            files = ();
            inputPaths = ();
            name = "Build Compose framework";
            outputPaths = ();
            runOnlyForDeploymentPostprocessing = 0;
            showEnvVarsInLog = 0;
            shellPath = /bin/sh;
            shellScript = "set -eu\ncd \"$SRCROOT/..\"\ncase \"$PLATFORM_NAME\" in\n  iphonesimulator) target=iosSimulatorArm64 ;;\n  iphoneos) target=iosArm64 ;;\n  *) exit 2 ;;\nesac\n./gradlew \"-PkoTarget=$target\" :mobile:embedAndSignAppleFrameworkForXcode\n";
        };
        110000000000000000000009 = {
            isa = PBXSourcesBuildPhase;
            buildActionMask = 2147483647;
            files = (110000000000000000000016);
            runOnlyForDeploymentPostprocessing = 0;
        };
        110000000000000000000016 = { isa = PBXBuildFile; fileRef = 110000000000000000000005; };
        110000000000000000000010 = {
            isa = XCConfigurationList;
            buildConfigurations = (110000000000000000000012, 110000000000000000000013);
            defaultConfigurationIsVisible = 0;
            defaultConfigurationName = Release;
        };
        110000000000000000000011 = {
            isa = XCConfigurationList;
            buildConfigurations = (110000000000000000000014, 110000000000000000000015);
            defaultConfigurationIsVisible = 0;
            defaultConfigurationName = Release;
        };
        110000000000000000000012 = {
            isa = XCBuildConfiguration;
            buildSettings = { SDKROOT = iphoneos; ONLY_ACTIVE_ARCH = YES; SWIFT_OPTIMIZATION_LEVEL = "-Onone"; };
            name = Debug;
        };
        110000000000000000000013 = {
            isa = XCBuildConfiguration;
            buildSettings = { SDKROOT = iphoneos; DEBUG_INFORMATION_FORMAT = "dwarf-with-dsym"; };
            name = Release;
        };
        110000000000000000000014 = {
            isa = XCBuildConfiguration;
            baseConfigurationReference = 110000000000000000000017;
            buildSettings = {};
            name = Debug;
        };
        110000000000000000000015 = {
            isa = XCBuildConfiguration;
            baseConfigurationReference = 110000000000000000000017;
            buildSettings = {};
            name = Release;
        };
        110000000000000000000017 = { isa = PBXFileReference; lastKnownFileType = text.xcconfig; path = App.xcconfig; sourceTree = "<group>"; };
    };
    rootObject = 110000000000000000000001;
}
