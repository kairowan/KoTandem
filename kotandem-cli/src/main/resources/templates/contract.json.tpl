{
    "format": "kotandem-contract-manifest",
    "version": 1,
    "apis": [
        {
            "api": "@pkg@.contract.api.GreetingApi",
            "methods": [
                {
                    "method": "hello",
                    "route": "v1.greeting.hello",
                    "streaming": false,
                    "anonymous": false,
                    "readOnly": false,
                    "idempotent": false,
                    "roles": [],
                    "permissions": [],
                    "parameters": [
                        {
                            "name": "name",
                            "type": {
                                "name": "kotlin.String",
                                "nullable": false,
                                "arguments": []
                            },
                            "constraints": []
                        }
                    ],
                    "returns": {
                        "name": "kotlin.String",
                        "nullable": false,
                        "arguments": []
                    }
                }
            ]
        }
    ],
    "types": []
}
