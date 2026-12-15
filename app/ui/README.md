# UI

This project is bootstrapped by [aurelia 2](https://github.com/aurelia/new).  
For more information about `aurelia` visit [aurelia.io](https://aurelia.io) or [docs.aurelia.io](https://docs.aurelia.io).  

Make sure you have the following tools installed:
* Node.js version 22 or higher
* Code editor of your choice
* A https proxy when testing with Web-eID

## Run project
1. Change directory to the project folder using the cli
2. `npm install` to install packages
3. `npm start` to start up a Vite development server running on port `9000`

### Useful commands
* `npm run build` which produces a build in the `dist/` folder
* `npm run test` to run unit tests
* `npm run test:watch` to run unit tests in watch mode
* `npm run lint` before committing to validate TypeScript, CSS, and translations
* `npm run lint:translations` to check that source translation keys exist in every locale and that locale keys are sorted
* `npm run translations:sort` to sort all locale keys recursively

## Web-eID
* Follow the [Let’s Peppol onboarding instructions](https://be.letspeppol.org/onboarding) to install the desktop software for your operating system and enable the Web eID browser extension.
* Restart your browser, connect your card reader, and insert your Belgian eID.
* Open `/onboarding` on your local HTTPS instance and select **Check Web eID** to verify the setup.

## Nix development environment

A `devenv` environment is available in the `dev/ui` directory. Make sure you have [`devenv`](https://devenv.sh/getting-started/) installed, and optionally install [`direnv`](https://devenv.sh/automatic-shell-activation/) for automatic shell activation. If you don’t use `direnv`, you’ll need to run `devenv shell` manually from the `dev/ui` directory. When working in this environment, add the `--prefix ../../ui` option to commands like `npm install` so they target the actual project directory.
